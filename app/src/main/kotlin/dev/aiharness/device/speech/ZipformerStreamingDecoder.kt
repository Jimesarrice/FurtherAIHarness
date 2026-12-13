package dev.aiharness.device.speech

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.AppLocalChatModelSource
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * One local streaming decode session per [decode] call, not a capture engine. The host must
 * authorize LOCAL_STREAMING and supply already-owned PCM and verified, compatible local model
 * files that stay stable through the session. This layer never fetches or installs assets.
 *
 * Uses the existing speech/meeting-side reservation, from the first valid chunk through native
 * cleanup. The caller must not already hold it or hold locks needed for chat cache unloading.
 * Like the short decoder, this call does not request consent to run alongside local chat.
 */
internal class ZipformerStreamingDecoder(
    private val assetsReady: () -> Boolean,
    private val openRecognizer: () -> Recognizer,
    private val unloadIdleChat: suspend () -> Unit,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
) {
    /** The host owns integrity/readiness and keeps these app-local files in place. */
    class LocalModelFiles(val encoder: File, val decoder: File, val joiner: File, val tokens: File) {
        fun readable() = listOf(encoder, decoder, joiner, tokens).all {
            it.isAbsolute && it.isFile && it.canRead()
        }
    }

    constructor(files: LocalModelFiles, assetsReady: () -> Boolean, localModels: AppLocalChatModelSource) : this(
        assetsReady = { assetsReady() && files.readable() },
        openRecognizer = { openSherpaRecognizer(files) },
        unloadIdleChat = localModels::unloadForMeeting,
    )

    /** Replaces the whole session draft, never a delta or a final. Empty text clears it. */
    class Draft(val text: String) {
        val route: SpeechInputRoute get() = SpeechInputRoute.LOCAL_STREAMING
    }

    enum class Outcome {
        INPUT_EXHAUSTED, INVALID_PCM_FORMAT, EMPTY_PCM, EMPTY_CHUNK, CHUNK_TOO_LONG, SESSION_TOO_LONG,
        LOCAL_INFERENCE_BUSY, ASSETS_NOT_READY, DECODE_LIMIT, DECODE_FAILED,
    }

    /**
     * Pulls signed 16-bit mono PCM at 16 kHz, 1–[MAX_CHUNK_SAMPLES] samples per chunk and at
     * most [MAX_SESSION_SAMPLES] overall. The returned array is borrowed read-only until the
     * next pull or until this call exits. Both callbacks run serially on the worker; there is
     * no internal queue. Null ends input without flushing, endpointing or emitting a final.
     * Empty input is a failure; valid input without a hypothesis simply emits no draft.
     * Only changed drafts are delivered. On failure the host must discard any earlier drafts.
     *
     * Cancel the calling coroutine to abort (including idle input); the host owns any wall-clock
     * deadline. In-flight JNI cannot be interrupted: cleanup waits for its return and drops
     * late results. A draft callback already entered is not retractable; the host must invalidate
     * its own session before cancelling if it queues results elsewhere.
     */
    suspend fun decode(
        sampleRateHz: Int,
        channelCount: Int,
        nextChunk: suspend () -> ShortArray?,
        onDraft: suspend (Draft) -> Unit,
    ): Outcome = try {
        currentCoroutineContext().ensureActive()
        if (sampleRateHz != SAMPLE_RATE_HZ || channelCount != 1) {
            Outcome.INVALID_PCM_FORMAT
        } else withContext(worker) {
            val first = nextChunk()
            ensureActive()
            if (first == null) return@withContext Outcome.EMPTY_PCM
            chunkError(first, 0)?.let { return@withContext it }

            try {
                LocalInferenceGuard.beginMeeting()
            } catch (_: IllegalStateException) {
                return@withContext Outcome.LOCAL_INFERENCE_BUSY
            }
            try {
                decodeAdmitted(first, nextChunk, onDraft)
            } finally {
                LocalInferenceGuard.endMeeting()
            }
        }
    } catch (_: CancellationException) {
        // Do not expose dependency messages or suppressed cleanup exceptions.
        throw CancellationException()
    } catch (_: Exception) {
        failureUnlessCancelled()
    } catch (_: LinkageError) {
        failureUnlessCancelled()
    }

    private suspend fun decodeAdmitted(
        first: ShortArray,
        nextChunk: suspend () -> ShortArray?,
        onDraft: suspend (Draft) -> Unit,
    ): Outcome {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (!hasReadyAssets()) return Outcome.ASSETS_NOT_READY
        context.ensureActive()
        // Finish unloading detached caches before relinquishing the reservation, even on cancellation.
        if (!LocalInferenceGuard.concurrentAllowed) withContext(NonCancellable) { unloadIdleChat() }

        return withSession { session ->
            var chunk = first
            while (true) {
                session.accept(chunk, onDraft)?.let { return@withSession it }
                context.ensureActive()
                chunk = nextChunk() ?: break
            }
            context.ensureActive()
            Outcome.INPUT_EXHAUSTED
        }
    }

    internal fun hasReadyAssets(): Boolean = assetsReady()

    /** Caller checks assets and handles admission/unloading first. Use the driver only within [block]. */
    internal suspend fun <T> withSession(block: suspend (Session) -> T): T = withRecognizer { recognizer ->
        recognizer.createStream().use { stream ->
            currentCoroutineContext().ensureActive()
            block(Session(stream))
        }
    }

    /** Reuse one installed recognizer for multiple bounded streams under the host's speech lease. */
    internal suspend fun <T> withRecognizer(block: suspend (Recognizer) -> T): T {
        val context = currentCoroutineContext()
        context.ensureActive()
        return openRecognizer().use { recognizer ->
            context.ensureActive()
            block(recognizer)
        }
    }

    sealed interface FinishResult {
        class Text(val text: String) : FinishResult
        enum class Failure : FinishResult { DECODE_LIMIT, EMPTY_TEXT, TEXT_TOO_LONG }
    }

    internal class Session(private val stream: Stream) {
        private var accepted = 0
        private var lastDraft = ""
        private var finished = false

        suspend fun accept(chunk: ShortArray, onDraft: suspend (Draft) -> Unit): Outcome? {
            val context = currentCoroutineContext()
            context.ensureActive()
            check(!finished)
            chunkError(chunk, accepted)?.let { return it }
            val samples = FloatArray(chunk.size) { chunk[it] / 32768f }
            try {
                context.ensureActive()
                stream.acceptWaveform(samples)
            } finally {
                samples.fill(0f)
            }
            accepted += chunk.size

            val steps = drain(MAX_DECODE_STEPS_PER_CHUNK) ?: return Outcome.DECODE_LIMIT
            if (steps > 0) {
                val text = stream.result().trim()
                context.ensureActive()
                if (text != lastDraft) {
                    lastDraft = text
                    onDraft(Draft(text))
                }
            }
            return null
        }

        /** Call only after clean EOF. The result is read anew, never taken from lastDraft. */
        suspend fun finish(): FinishResult {
            val context = currentCoroutineContext()
            context.ensureActive()
            check(!finished && accepted > 0)
            finished = true
            stream.inputFinished()
            drain(MAX_FINISH_DECODE_STEPS) ?: return FinishResult.Failure.DECODE_LIMIT
            val raw = stream.result()
            context.ensureActive()
            if (raw.length > MAX_FINAL_TEXT_LENGTH) return FinishResult.Failure.TEXT_TOO_LONG
            val text = raw.trim()
            return if (text.isEmpty()) FinishResult.Failure.EMPTY_TEXT else FinishResult.Text(text)
        }

        /** null means more ready frames remained when the decode budget ran out. */
        private suspend fun drain(limit: Int): Int? {
            val context = currentCoroutineContext()
            var steps = 0
            while (true) {
                context.ensureActive()
                val ready = stream.isReady()
                context.ensureActive()
                if (!ready) return steps
                if (steps == limit) return null
                stream.decode()
                steps++
            }
        }
    }

    private suspend fun failureUnlessCancelled(): Outcome {
        if (!currentCoroutineContext().isActive) throw CancellationException()
        return Outcome.DECODE_FAILED
    }

    interface Recognizer : Closeable {
        fun createStream(): Stream
    }

    interface Stream : Closeable {
        /** Consumes the samples synchronously; do not retain the array. */
        fun acceptWaveform(samples: FloatArray)
        fun inputFinished()
        fun isReady(): Boolean
        fun decode()
        fun result(): String
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val MAX_CHUNK_SAMPLES = SAMPLE_RATE_HZ / 2 // 0.5 seconds
        const val MAX_SESSION_SAMPLES = SAMPLE_RATE_HZ * 30
        const val MAX_DECODE_STEPS_PER_CHUNK = 32
        const val MAX_FINISH_DECODE_STEPS = 32
        const val MAX_FINAL_TEXT_LENGTH = 16_384

        internal fun chunkError(pcm: ShortArray, accepted: Int): Outcome? = when {
            pcm.isEmpty() -> Outcome.EMPTY_CHUNK
            pcm.size > MAX_CHUNK_SAMPLES -> Outcome.CHUNK_TOO_LONG
            pcm.size > MAX_SESSION_SAMPLES - accepted -> Outcome.SESSION_TOO_LONG
            else -> null
        }

        private fun openSherpaRecognizer(files: LocalModelFiles): Recognizer {
            // Despite the API name, this is the filesystem constructor of the local JNI runtime.
            val native = OnlineRecognizer(
                assetManager = null,
                config = OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE_HZ, featureDim = 80),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = files.encoder.path,
                            decoder = files.decoder.path,
                            joiner = files.joiner.path,
                        ),
                        tokens = files.tokens.path,
                        numThreads = 2,
                        debug = false,
                        provider = "cpu",
                    ),
                    enableEndpoint = false,
                    decodingMethod = "greedy_search",
                ),
            )
            return object : Recognizer {
                override fun createStream(): Stream {
                    val stream = native.createStream(hotwords = "")
                    check(stream.ptr != 0L)
                    return object : Stream {
                        override fun acceptWaveform(samples: FloatArray) = stream.acceptWaveform(samples, SAMPLE_RATE_HZ)
                        override fun inputFinished() = stream.inputFinished()
                        override fun isReady() = native.isReady(stream)
                        override fun decode() = native.decode(stream)
                        override fun result() = native.getResult(stream).text
                        override fun close() = stream.release()
                    }
                }

                override fun close() = native.release()
            }
        }
    }
}
