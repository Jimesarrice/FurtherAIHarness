package dev.aiharness.device.speech

import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.speech.LocalStreamingPcmPipeline.Result as StreamingResult
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.Result as QwenResult
import dev.aiharness.device.speech.SileroVadSegmenter.Boundary
import dev.aiharness.device.speech.ZipformerStreamingDecoder.Draft
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Two local passes over host-owned PCM, not a capture engine. The host authorizes both routes
 * and must not hold speech admission or locks needed to unload idle chat. Each stage manages
 * its own admission and native cleanup; the next stage can be refused if another caller wins it.
 */
internal class LocalTwoPassPcmPipeline(
    private val streaming: LocalStreamingPcmPipeline,
    private val decodeSentence: suspend (ShortArray, Int, Int) -> QwenResult,
    /** Returns a fresh, exclusively owned buffer. Injectable to verify erasure. */
    private val allocateRetention: (Int) -> ShortArray = ::ShortArray,
) {
    constructor(streaming: LocalStreamingPcmPipeline, qwen: Qwen3AsrShortDecoder) : this(streaming, qwen::decode)

    class FinalSentence(val sentenceIndex: Int, val boundary: Boundary, val text: String) {
        val route: SpeechInputRoute get() = SpeechInputRoute.LOCAL_QWEN
    }

    sealed interface Result {
        data class StreamingOnlyFailed(val reason: ZipformerStreamingDecoder.FinishResult.Failure) : Result
        data class StreamingOnlyCompleted(val text: String?) : Result
        /** All sentences in spoken order; valid silence completes with an empty list. */
        data class Completed(val sentences: List<FinalSentence>) : Result
        data class StreamingFailed(val reason: StreamingResult.Failure) : Result
        data class InvalidBoundary(val sentenceIndex: Int) : Result
        data class SentenceTooLong(val sentenceIndex: Int) : Result
        data class FinalizationFailed(val sentenceIndex: Int, val reason: Qwen3AsrShortDecoder.FailureReason) : Result
    }

    /**
     * Pulls 16 kHz mono PCM with SP10's chunk/session limits and backpressure. Each borrowed
     * chunk must stay unchanged until the next pull or SP10 completes; we retain only a copy.
     * [onDraft] replaces the entire provisional session text, not a sentence's text. No draft
     * is aligned to a boundary, and the only final output is the returned complete batch.
     * A callback already entered cannot be retracted. The host must clear that session's draft
     * on failure/cancellation and ignore queued callbacks after invalidating the session.
     * Cancellation waits for in-flight native cleanup; it does not interrupt JNI immediately.
     */
    suspend fun run(
        sampleRateHz: Int,
        channelCount: Int,
        nextChunk: suspend () -> ShortArray?,
        onDraft: suspend (Draft) -> Unit,
    ): Result = run(sampleRateHz, channelCount, nextChunk, onDraft, inputLifecycle = null)

    suspend fun run(
        sampleRateHz: Int,
        channelCount: Int,
        nextChunk: suspend () -> ShortArray?,
        onDraft: suspend (Draft) -> Unit,
        inputLifecycle: LocalStreamingPcmPipeline.InputLifecycle?,
    ): Result {
        var retained: ShortArray? = null
        var sampleCount = 0
        val result = try {
            val firstPass = streaming.run(sampleRateHz, channelCount, nextChunk = {
                val chunk = nextChunk()
                currentCoroutineContext().ensureActive()
                // Do not retain invalid chunks. SP10 still owns validation and failure reporting.
                if (chunk != null && ZipformerStreamingDecoder.chunkError(chunk, sampleCount) == null) {
                    val pcm = retained ?: allocateRetention(ZipformerStreamingDecoder.MAX_SESSION_SAMPLES)
                        .also { retained = it }
                    chunk.copyInto(pcm, destinationOffset = sampleCount)
                    sampleCount += chunk.size
                }
                chunk
            }, onDraft = onDraft, inputLifecycle = inputLifecycle)
            currentCoroutineContext().ensureActive()
            when (firstPass) {
                is StreamingResult.Failure -> Result.StreamingFailed(firstPass)
                // run() has already closed both native stages and released its reservation.
                is StreamingResult.Completed -> finalizeSentences(firstPass.boundaries, retained, sampleCount)
            }
        } finally {
            retained?.fill(0)
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    private suspend fun finalizeSentences(boundaries: List<Boundary>, pcm: ShortArray?, sampleCount: Int): Result {
        var previousEnd = 0
        for ((index, boundary) in boundaries.withIndex()) {
            val (start, end) = boundary
            if (start < previousEnd || end <= start || end > sampleCount) return Result.InvalidBoundary(index)
            if (end - start > Qwen3AsrShortDecoder.MAX_SAMPLES) return Result.SentenceTooLong(index)
            previousEnd = end
        }

        val finals = ArrayList<FinalSentence>(boundaries.size)
        for ((index, boundary) in boundaries.withIndex()) {
            currentCoroutineContext().ensureActive()
            val slice = checkNotNull(pcm).copyOfRange(boundary.startSample, boundary.endSampleExclusive)
            val decoded = try {
                decodeSentence(slice, Qwen3AsrShortDecoder.SAMPLE_RATE_HZ, 1)
            } finally {
                slice.fill(0)
            }
            currentCoroutineContext().ensureActive()
            when (decoded) {
                is QwenResult.Failure -> return Result.FinalizationFailed(index, decoded.reason)
                is QwenResult.Success -> finals += FinalSentence(index, boundary, decoded.text)
            }
        }
        return Result.Completed(finals.toList())
    }
}
