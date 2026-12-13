package dev.aiharness.device.speech

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.AppLocalChatModelSource
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.SpeechResultQuality
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * One-shot local finalization, not a capture engine. The caller must authorize LOCAL_QWEN
 * and already own the input; a system recognition failure supplies no PCM to retry here.
 * Samples are borrowed read-only: the caller must keep the array unchanged until this call
 * finishes. Accepts 1–160,000 signed 16-bit samples at 16 kHz, mono (at most 10 seconds).
 *
 * Takes the existing guard's speech/meeting-side reservation (not a chat lease) through
 * native cleanup. An active meeting, another short decode or model maintenance excludes it.
 * Chat overlap is subject to the guard's RAM policy; otherwise the idle chat cache must be
 * unloaded before native load. This call never requests parallel-use consent. Do not call
 * while holding the guard's speech-side reservation or a mutex needed for chat unloading.
 * The reservation excludes model deletion and new ASR imports. Existing downloads/imports
 * must be idle at the readiness check; downloads started later skip verified ASR files.
 *
 * Each call owns its recognizer and stream; neither is shared or cached. In-flight JNI
 * cannot be interrupted safely: cancellation waits for it to return and cleanup to finish,
 * and does not deliver a result. The adapter clears its converted JVM PCM; native memory is
 * released, not guaranteed to be erased. There is no capture, persistence, or route fallback.
 */
internal class Qwen3AsrShortDecoder(
    private val assetsReady: () -> Boolean,
    private val openRecognizer: () -> Recognizer,
    private val unloadIdleChat: suspend () -> Unit,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(assets: SpeechAssets, localModels: AppLocalChatModelSource) : this(
        assetsReady = { !assets.running.value && assets.ready(asr = true) },
        openRecognizer = { SherpaRecognizer(openQwen3AsrRecognizer(assets)) },
        unloadIdleChat = localModels::unloadForMeeting,
    )

    /** Only for callers holding verified, stable files through native cleanup. */
    constructor(files: Qwen3AsrModelFiles, localModels: AppLocalChatModelSource) : this(
        assetsReady = { true },
        openRecognizer = { SherpaRecognizer(openQwen3AsrRecognizer(files)) },
        unloadIdleChat = localModels::unloadForMeeting,
    )

    sealed interface Result {
        class Success(val text: String) : Result {
            val route: SpeechInputRoute get() = SpeechInputRoute.LOCAL_QWEN
        }

        data class Failure(val reason: FailureReason) : Result
    }

    enum class FailureReason {
        INVALID_PCM_FORMAT, EMPTY_PCM, PCM_TOO_LONG, ASSETS_NOT_READY, LOCAL_INFERENCE_BUSY,
        EMPTY_RESULT, REPETITIVE_RESULT, AUDIO_NOT_AUTHORIZED, DECODE_FAILED,
    }

    suspend fun decode(pcm: ShortArray, sampleRateHz: Int, channelCount: Int): Result {
        currentCoroutineContext().ensureActive()
        if (sampleRateHz != SAMPLE_RATE_HZ || channelCount != 1) return Result.Failure(FailureReason.INVALID_PCM_FORMAT)
        if (pcm.isEmpty()) return Result.Failure(FailureReason.EMPTY_PCM)
        if (pcm.size > MAX_SAMPLES) return Result.Failure(FailureReason.PCM_TOO_LONG)

        return withContext(worker) {
            try {
                LocalInferenceGuard.beginMeeting()
            } catch (_: IllegalStateException) {
                ensureActive()
                return@withContext Result.Failure(FailureReason.LOCAL_INFERENCE_BUSY)
            }
            val result = try {
                decodeAdmitted(pcm)
            } finally {
                LocalInferenceGuard.endMeeting()
            }
            ensureActive()
            result
        }
    }

    private suspend fun decodeAdmitted(pcm: ShortArray): Result = try {
        if (!assetsReady()) {
            Result.Failure(FailureReason.ASSETS_NOT_READY)
        } else {
            val context = currentCoroutineContext()
            context.ensureActive()
            // Once idle caches are detached, finish unloading before releasing the guard.
            if (!LocalInferenceGuard.concurrentAllowed) withContext(NonCancellable) { unloadIdleChat() }
            context.ensureActive()
            val samples = FloatArray(pcm.size) { pcm[it] / 32768f }
            val reading = try {
                context.ensureActive()
                openRecognizer().use { recognizer ->
                    context.ensureActive()
                    recognizer.createStream().use { stream ->
                        context.ensureActive()
                        stream.acceptWaveform(samples)
                        context.ensureActive()
                        stream.decode()
                        context.ensureActive()
                        stream.result()
                    }
                }
            } finally {
                samples.fill(0f)
            }
            context.ensureActive()
            val text = reading.text.trim()
            when {
                text.isEmpty() -> Result.Failure(FailureReason.EMPTY_RESULT)
                qwen3AsrRepetitive(reading.text, reading.tokenCount) -> Result.Failure(FailureReason.REPETITIVE_RESULT)
                else -> Result.Success(text)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: SecurityException) {
        Result.Failure(FailureReason.AUDIO_NOT_AUTHORIZED)
    } catch (_: Exception) {
        Result.Failure(FailureReason.DECODE_FAILED)
    } catch (_: LinkageError) {
        // A missing or unusable JNI library is not a transcript, either.
        Result.Failure(FailureReason.DECODE_FAILED)
    }

    interface Recognizer : Closeable {
        fun createStream(): Stream
    }

    interface Stream : Closeable {
        fun acceptWaveform(samples: FloatArray)
        fun decode()
        fun result(): Reading
    }

    class Reading(val text: String, val tokenCount: Int)

    private class SherpaRecognizer(private val native: OfflineRecognizer) : Recognizer {
        override fun createStream(): Stream {
            val stream = native.createStream()
            return object : Stream {
                override fun acceptWaveform(samples: FloatArray) = stream.acceptWaveform(samples, SAMPLE_RATE_HZ)
                override fun decode() = native.decode(stream)
                override fun result() = native.getResult(stream).let { Reading(it.text, it.tokens.size) }
                override fun close() = stream.release()
            }
        }

        override fun close() = native.release()
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val MAX_SAMPLES = SAMPLE_RATE_HZ * 10

        /** Session only; no admission, readiness checks, or cache unloading. */
        fun openPreparedRecognizer(files: Qwen3AsrModelFiles): Recognizer =
            SherpaRecognizer(openQwen3AsrRecognizer(files))
    }
}

internal class Qwen3AsrModelFiles private constructor(
    val convFrontend: File,
    val encoder: File,
    val decoder: File,
    val tokenizer: File,
) {
    companion object {
        /** Resolve each file the recognizer needs, including the contents of the tokenizer directory. */
        fun resolve(file: (String) -> File?): Qwen3AsrModelFiles? {
            val frontend = file("conv_frontend.onnx") ?: return null
            val encoder = file("encoder.int8.onnx") ?: return null
            val decoder = file("decoder.int8.onnx") ?: return null
            val tokenizer = file("tokenizer/merges.txt")?.parentFile ?: return null
            if (file("tokenizer/vocab.json")?.parentFile != tokenizer ||
                file("tokenizer/tokenizer_config.json")?.parentFile != tokenizer
            ) return null
            return Qwen3AsrModelFiles(frontend, encoder, decoder, tokenizer)
        }
    }
}

/** Shared with the meeting worker; the caller owns readiness checks and recognizer lifetime. */
internal fun openQwen3AsrRecognizer(assets: SpeechAssets): OfflineRecognizer =
    openQwen3AsrRecognizer(checkNotNull(Qwen3AsrModelFiles.resolve { assets.file("qwen3-asr-1.7b/$it") }))

private fun openQwen3AsrRecognizer(files: Qwen3AsrModelFiles): OfflineRecognizer =
    OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = OfflineModelConfig(
        qwen3Asr = OfflineQwen3AsrModelConfig(
            convFrontend = files.convFrontend.path,
            encoder = files.encoder.path,
            decoder = files.decoder.path,
            tokenizer = files.tokenizer.path,
            maxTotalLen = 1024,
            maxNewTokens = 256,
        ),
        numThreads = 3,
        provider = "cpu",
        modelType = "qwen3_asr",
    )))

internal fun qwen3AsrRepetitive(text: String, tokenCount: Int): Boolean =
    tokenCount >= 255 || SpeechResultQuality.repetitive(text)
