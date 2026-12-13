package dev.aiharness.device.speech

import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.speech.SileroVadSegmenter.Boundary
import dev.aiharness.device.speech.SileroVadSegmenter.Outcome as VadOutcome
import dev.aiharness.device.speech.ZipformerStreamingDecoder.Draft
import dev.aiharness.device.speech.ZipformerStreamingDecoder.FinishResult
import dev.aiharness.device.speech.ZipformerStreamingDecoder.Outcome as DecodeOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * One local PCM session, not a speech input entry point. The host authorizes the route and keeps
 * verified, compatible model files readable and unchanged through cleanup. Do not call with a
 * pre-held speech reservation or locks needed for idle-chat unloading.
 */
internal class LocalStreamingPcmPipeline(
    private val decoder: ZipformerStreamingDecoder,
    private val segmenter: SileroVadSegmenter,
    /** Host's idle-chat eviction (normally AppLocalChatModelSource.unloadForMeeting). */
    private val unloadIdleChat: suspend () -> Unit,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
) {
    sealed interface Result {
        /** Offsets in original PCM, independent of the drafts and not transcript alignment. */
        data class Completed(val boundaries: List<Boundary>) : Result

        enum class Failure : Result {
            INVALID_PCM_FORMAT, EMPTY_PCM, EMPTY_CHUNK, CHUNK_TOO_LONG, SESSION_TOO_LONG,
            LOCAL_INFERENCE_BUSY, ASSETS_NOT_READY, VAD_MODEL_NOT_READY, DECODE_LIMIT,
            SEGMENT_LIMIT, VAD_FAILED, ZIPFORMER_INIT_FAILED, SILERO_INIT_FAILED, NATIVE_UNAVAILABLE, PIPELINE_FAILED,
        }
    }

    sealed interface FinishedResult {
        /** Whole-session text; null means VAD detected no speech. Not aligned to boundaries. */
        class Completed(val text: String?) : FinishedResult
        data class PipelineFailed(val reason: Result.Failure) : FinishedResult
        data class FinalizationFailed(val reason: FinishResult.Failure) : FinishedResult
    }

    /**
     * Optional live source bracket. Start only after admission, eviction and both native sessions
     * are ready. Release (also on start/consume failure) before VAD flush or native session close.
     * The decoder owns admission throughout. Take only a non-waiting mic reservation after start;
     * never enter an admission or eviction path while holding that mic reservation. Release must
     * not wait for the decoder, and EOF must not precede release of capture resources. With no
     * bracket, retain the PCM-only path's pre-admission pull.
     */
    class InputLifecycle(val start: () -> Unit, val release: suspend () -> Unit)

    /**
     * Host supplies signed 16-bit mono PCM at 16 kHz, at most 8,000 samples per pull and 480,000
     * per session. Null ends input. Each array is borrowed read-only until the next pull or exit.
     * On one worker, both stages consume that chunk (decode then VAD) before any draft callback
     * and before the next pull. No queue or PCM retention between pulls other than VAD's window.
     *
     * Each draft replaces the whole previous draft, including an empty draft that clears it.
     * Drafts may arrive before EOF and are never finals; discard them on any failure/cancellation.
     * Boundaries are returned only on success after VAD flush and both stages' native cleanup.
     * In-flight native calls cannot be interrupted. A callback already entered cannot be retracted;
     * invalidate the host session before cancellation if forwarding results to another queue.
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
        inputLifecycle: InputLifecycle?,
    ): Result = consume(sampleRateHz, channelCount, nextChunk, onDraft, inputLifecycle, { it }) { _, boundaries ->
        Result.Completed(boundaries.toList())
    }

    /** Opt-in: clean EOF and a successful VAD flush are required before finishing Zipformer. */
    suspend fun runWithFinalText(
        sampleRateHz: Int,
        channelCount: Int,
        nextChunk: suspend () -> ShortArray?,
        onDraft: suspend (Draft) -> Unit,
        inputLifecycle: InputLifecycle? = null,
    ): FinishedResult = consume(sampleRateHz, channelCount, nextChunk, onDraft, inputLifecycle,
        { FinishedResult.PipelineFailed(it) },
    ) { session, boundaries ->
        if (boundaries.isEmpty()) FinishedResult.Completed(null)
        else when (val result = session.finish()) {
            is FinishResult.Text -> FinishedResult.Completed(result.text)
            is FinishResult.Failure -> FinishedResult.FinalizationFailed(result)
        }
    }

    private suspend fun <T> consume(
        sampleRateHz: Int,
        channelCount: Int,
        nextChunk: suspend () -> ShortArray?,
        onDraft: suspend (Draft) -> Unit,
        inputLifecycle: InputLifecycle?,
        failure: (Result.Failure) -> T,
        complete: suspend (ZipformerStreamingDecoder.Session, List<Boundary>) -> T,
    ): T = try {
        currentCoroutineContext().ensureActive()
        if (sampleRateHz != ZipformerStreamingDecoder.SAMPLE_RATE_HZ || channelCount != 1) {
            failure(Result.Failure.INVALID_PCM_FORMAT)
        } else withContext(worker) {
            val first = if (inputLifecycle == null) {
                val chunk = nextChunk()
                ensureActive()
                if (chunk == null) return@withContext failure(Result.Failure.EMPTY_PCM)
                ZipformerStreamingDecoder.chunkError(chunk, 0)?.let { return@withContext failure(it.toFailure()) }
                chunk
            } else null

            try {
                LocalInferenceGuard.beginMeeting()
            } catch (_: IllegalStateException) {
                return@withContext failure(Result.Failure.LOCAL_INFERENCE_BUSY)
            }
            val result = try {
                ensureActive()
                if (!decoder.hasReadyAssets()) return@withContext failure(Result.Failure.ASSETS_NOT_READY)
                ensureActive()
                if (!segmenter.hasReadyModel()) return@withContext failure(Result.Failure.VAD_MODEL_NOT_READY)
                ensureActive()
                if (!LocalInferenceGuard.concurrentAllowed) withContext(NonCancellable) { unloadIdleChat() }

                runAdmitted(first, nextChunk, onDraft, inputLifecycle, failure, complete)
            } finally {
                LocalInferenceGuard.endMeeting()
            }
            ensureActive()
            result
        }
    } catch (_: CancellationException) {
        throw CancellationException()
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        failure(Result.Failure.PIPELINE_FAILED)
    } catch (_: LinkageError) {
        currentCoroutineContext().ensureActive()
        failure(Result.Failure.PIPELINE_FAILED)
    }

    private suspend fun <T> runAdmitted(
        first: ShortArray?,
        nextChunk: suspend () -> ShortArray?,
        onDraft: suspend (Draft) -> Unit,
        inputLifecycle: InputLifecycle?,
        failure: (Result.Failure) -> T,
        complete: suspend (ZipformerStreamingDecoder.Session, List<Boundary>) -> T,
    ): T {
        var initializationFailure: Result.Failure? = Result.Failure.ZIPFORMER_INIT_FAILED
        return try {
            decoder.withSession { decode ->
                initializationFailure = Result.Failure.SILERO_INIT_FAILED
                segmenter.withSession vadSession@ { vad ->
                    initializationFailure = null
                    val context = currentCoroutineContext()
                    val boundaries = mutableListOf<Boundary>()
                    val collectBoundary: suspend (Boundary) -> Unit = { boundaries.add(it) }
                    try {
                        context.ensureActive()
                        inputLifecycle?.start?.invoke()
                        var chunk = first ?: nextChunk() ?: return@vadSession failure(Result.Failure.EMPTY_PCM)
                        while (true) {
                            var draft: Draft? = null
                            decode.accept(chunk) { draft = it }?.let { return@vadSession failure(it.toFailure()) }
                            vad.accept(chunk, collectBoundary)?.let { return@vadSession failure(it.toFailure()) }
                            context.ensureActive()
                            draft?.let { onDraft(it) }
                            context.ensureActive()
                            chunk = nextChunk() ?: break
                        }
                    } finally {
                        if (inputLifecycle != null) withContext(NonCancellable) { inputLifecycle.release() }
                    }
                    vad.finish(collectBoundary)?.let { return@vadSession failure(it.toFailure()) }
                    context.ensureActive()
                    complete(decode, boundaries)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkageError) {
            val stage = initializationFailure ?: throw e
            currentCoroutineContext().ensureActive()
            android.util.Log.w("AIH-STREAMING", "stage=$stage error=${e.javaClass.simpleName}")
            failure(Result.Failure.NATIVE_UNAVAILABLE)
        } catch (e: Exception) {
            val stage = initializationFailure ?: throw e
            currentCoroutineContext().ensureActive()
            android.util.Log.w("AIH-STREAMING", "stage=$stage error=${e.javaClass.simpleName}")
            failure(stage)
        }
    }

    private fun DecodeOutcome.toFailure(): Result.Failure = when (this) {
        DecodeOutcome.EMPTY_CHUNK -> Result.Failure.EMPTY_CHUNK
        DecodeOutcome.CHUNK_TOO_LONG -> Result.Failure.CHUNK_TOO_LONG
        DecodeOutcome.SESSION_TOO_LONG -> Result.Failure.SESSION_TOO_LONG
        DecodeOutcome.DECODE_LIMIT -> Result.Failure.DECODE_LIMIT
        else -> Result.Failure.PIPELINE_FAILED
    }

    private fun VadOutcome.toFailure(): Result.Failure = when (this) {
        VadOutcome.SEGMENT_LIMIT -> Result.Failure.SEGMENT_LIMIT
        VadOutcome.VAD_FAILED -> Result.Failure.VAD_FAILED
        else -> Result.Failure.PIPELINE_FAILED
    }
}
