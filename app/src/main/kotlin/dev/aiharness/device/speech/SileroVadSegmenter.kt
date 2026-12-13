package dev.aiharness.device.speech

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeechSegment
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.AppLocalChatModelSource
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
 * Local sentence boundaries only. The host authorizes the operation and provides a verified,
 * compatible app-local Silero model file that stays unchanged and readable until cleanup.
 * This layer does not capture, fetch, install, persist, or verify model integrity or licensing.
 */
internal class SileroVadSegmenter(
    private val modelReady: () -> Boolean,
    private val openDetector: () -> Detector,
    private val unloadIdleChat: suspend () -> Unit,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(modelFile: File, localModels: AppLocalChatModelSource, pauses: Pauses? = null) : this(
        modelReady = { modelFile.isAbsolute && modelFile.isFile && modelFile.canRead() },
        openDetector = { openSherpaDetector(modelFile, pauses) },
        unloadIdleChat = localModels::unloadForMeeting,
    )

    enum class Admission {
        /** Takes/releases the existing speech reservation. The host must not already hold it. */
        STANDALONE,

        /** The host owns the reservation and required idle-chat unloading through all native cleanup. */
        HOST_HELD,
    }

    /** Silence that ends a sentence and the longest sentence before a forced split, in seconds. */
    data class Pauses(val minSilence: Float, val maxSpeech: Float)

    /** Half-open sample interval in the original session, starting at offset zero. No audio payload. */
    data class Boundary(val startSample: Int, val endSampleExclusive: Int)

    enum class Outcome {
        INPUT_EXHAUSTED, INVALID_PCM_FORMAT, EMPTY_PCM, EMPTY_CHUNK, CHUNK_TOO_LONG, SESSION_TOO_LONG,
        LOCAL_INFERENCE_BUSY, MODEL_NOT_READY, SEGMENT_LIMIT, VAD_FAILED,
    }

    /**
     * Pulls signed 16-bit mono PCM at 16 kHz, up to [MAX_CHUNK_SAMPLES] per chunk and
     * [MAX_SESSION_SAMPLES] per session. Arrays are host-owned and borrowed read-only; keep each
     * stable until the next pull or exit. Pulls and boundary callbacks run serially on the worker,
     * without prefetch or an adapter-side output queue. At most [MAX_SEGMENTS] ordered,
     * non-overlapping boundaries are delivered; the host may retain their offsets, not via this adapter.
     *
     * Null ends input. No chunks is EMPTY_PCM; a zero-length chunk is invalid. At a normal end the
     * last partial window is zero-padded for inference, then the detector is flushed. Padding is
     * never part of a boundary. Valid input with no detected speech succeeds with no callbacks.
     *
     * Choose HOST_HELD only in a structured call under the host's own admission, including any
     * required chat cache unload. This mode neither acquires nor releases the guard; a process-wide
     * active flag is only a sanity check, not proof of ownership. Do not hold locks needed for unloading.
     *
     * Discard prior boundaries on any failure/cancellation; a callback already entered cannot be
     * retracted. The host should invalidate its own session before cancellation if forwarding results.
     * The host owns deadlines. In-flight JNI is not interruptible: cleanup waits for it and discards
     * late results. Adapter-owned JVM audio buffers are cleared; host PCM is untouched and native
     * buffers are released, not guaranteed to be securely erased by the library.
     */
    suspend fun segment(
        sampleRateHz: Int,
        channelCount: Int,
        nextChunk: suspend () -> ShortArray?,
        admission: Admission = Admission.STANDALONE,
        onBoundary: suspend (Boundary) -> Unit,
    ): Outcome = try {
        currentCoroutineContext().ensureActive()
        if (sampleRateHz != SAMPLE_RATE_HZ || channelCount != 1) {
            Outcome.INVALID_PCM_FORMAT
        } else withContext(worker) {
            val first = nextChunk()
            ensureActive()
            if (first == null) return@withContext Outcome.EMPTY_PCM
            chunkError(first, 0)?.let { return@withContext it }

            if (admission == Admission.HOST_HELD) {
                if (!LocalInferenceGuard.meetingActive) return@withContext Outcome.LOCAL_INFERENCE_BUSY
                return@withContext segmentAdmitted(first, nextChunk, onBoundary, unload = false)
            }
            try {
                LocalInferenceGuard.beginMeeting()
            } catch (_: IllegalStateException) {
                return@withContext Outcome.LOCAL_INFERENCE_BUSY
            }
            try {
                segmentAdmitted(first, nextChunk, onBoundary, unload = !LocalInferenceGuard.concurrentAllowed)
            } finally {
                LocalInferenceGuard.endMeeting()
            }
        }
    } catch (_: CancellationException) {
        // Do not expose dependency messages or suppressed cleanup exceptions.
        throw CancellationException()
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        Outcome.VAD_FAILED
    } catch (_: LinkageError) {
        currentCoroutineContext().ensureActive()
        Outcome.VAD_FAILED
    }

    private suspend fun segmentAdmitted(
        first: ShortArray,
        nextChunk: suspend () -> ShortArray?,
        onBoundary: suspend (Boundary) -> Unit,
        unload: Boolean,
    ): Outcome {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (!hasReadyModel()) return Outcome.MODEL_NOT_READY
        context.ensureActive()
        // Finish disposing detached chat caches before giving up the standalone reservation.
        if (unload) withContext(NonCancellable) { unloadIdleChat() }

        return withSession { session ->
            var chunk = first
            while (true) {
                session.accept(chunk, onBoundary)?.let { return@withSession it }
                context.ensureActive()
                chunk = nextChunk() ?: break
            }
            session.finish(onBoundary) ?: Outcome.INPUT_EXHAUSTED
        }
    }

    internal fun hasReadyModel(): Boolean = modelReady()

    /** Caller checks the model and handles admission/unloading first. Use the driver only within [block]. */
    internal suspend fun <T> withSession(
        limits: Limits = Limits(MAX_SESSION_SAMPLES, MAX_SEGMENTS),
        block: suspend (Session) -> T,
    ): T {
        val context = currentCoroutineContext()
        context.ensureActive()
        return openDetector().use { detector ->
            context.ensureActive()
            val session = Session(detector, limits)
            try {
                block(session)
            } finally {
                session.clear()
            }
        }
    }

    internal data class Limits(val samples: Int, val segments: Int)

    internal class Session(private val detector: Detector, private val limits: Limits) {
        private val frame = FloatArray(WINDOW_SAMPLES)
        private var filled = 0
        private var accepted = 0
        private var fed = 0
        private var drained = 0
        private var lastEnd = 0

        suspend fun accept(chunk: ShortArray, onBoundary: suspend (Boundary) -> Unit): Outcome? {
            currentCoroutineContext().ensureActive()
            chunkError(chunk, accepted, limits.samples)?.let { return it }
            var offset = 0
            while (offset < chunk.size) {
                val count = minOf(frame.size - filled, chunk.size - offset)
                repeat(count) { frame[filled + it] = chunk[offset + it] / 32768f }
                offset += count
                filled += count
                if (filled == frame.size) {
                    feedFrame()
                    drain(fed, onBoundary)?.let { return it }
                }
            }
            accepted += chunk.size
            return null
        }

        suspend fun finish(onBoundary: suspend (Boundary) -> Unit): Outcome? {
            currentCoroutineContext().ensureActive()
            if (filled > 0) feedFrame()
            detector.flush()
            return drain(accepted, onBoundary)
        }

        fun clear() = frame.fill(0f)

        private suspend fun feedFrame() {
            val context = currentCoroutineContext()
            context.ensureActive()
            try {
                detector.acceptWaveform(frame)
            } finally {
                frame.fill(0f)
            }
            fed += frame.size
            filled = 0
            context.ensureActive()
        }

        private suspend fun drain(originalSamples: Int, onBoundary: suspend (Boundary) -> Unit): Outcome? {
            val context = currentCoroutineContext()
            while (true) {
                context.ensureActive()
                val empty = detector.isEmpty()
                context.ensureActive()
                if (empty) return null
                if (drained == limits.segments) return Outcome.SEGMENT_LIMIT
                val raw = detector.front()
                val start = raw.start
                val length = raw.samples.size
                raw.samples.fill(0f)
                context.ensureActive()
                // Check before addition. Never advertise malformed or overlapping offsets.
                if (start < lastEnd || start >= fed || length !in 1..(fed - start)) return Outcome.VAD_FAILED
                detector.pop()
                drained++
                context.ensureActive()
                val end = minOf(start + length, originalSamples)
                if (start < end) {
                    lastEnd = end
                    onBoundary(Boundary(start, end))
                }
            }
        }
    }

    interface Detector : Closeable {
        /** Consumes the window synchronously, without retaining its JVM array. */
        fun acceptWaveform(samples: FloatArray)
        fun isEmpty(): Boolean

        /** Returns an owned JVM copy; the adapter clears its samples even if the result is dropped. */
        fun front(): SpeechSegment
        fun pop()
        fun flush()
    }

    companion object {
        const val SAMPLE_RATE_HZ = ZipformerStreamingDecoder.SAMPLE_RATE_HZ
        const val MAX_CHUNK_SAMPLES = ZipformerStreamingDecoder.MAX_CHUNK_SAMPLES
        const val MAX_SESSION_SAMPLES = ZipformerStreamingDecoder.MAX_SESSION_SAMPLES
        const val MAX_SEGMENTS = 128
        const val WINDOW_SAMPLES = 512 // sherpa-onnx 1.12.40 Silero default at 16 kHz

        private fun chunkError(pcm: ShortArray, accepted: Int, maxSamples: Int = MAX_SESSION_SAMPLES): Outcome? = when {
            pcm.isEmpty() -> Outcome.EMPTY_CHUNK
            pcm.size > MAX_CHUNK_SAMPLES -> Outcome.CHUNK_TOO_LONG
            pcm.size > maxSamples - accepted -> Outcome.SESSION_TOO_LONG
            else -> null
        }

        internal fun openSherpaDetector(modelFile: File, pauses: Pauses? = null): Detector {
            val native = Vad(
                assetManager = null, // Existing filesystem constructor, not an Android asset lookup.
                config = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(model = modelFile.path, windowSize = WINDOW_SAMPLES).apply {
                        if (pauses != null) { minSilenceDuration = pauses.minSilence; maxSpeechDuration = pauses.maxSpeech }
                    },
                    sampleRate = SAMPLE_RATE_HZ,
                    numThreads = 1,
                    provider = "cpu",
                    debug = false,
                ),
            )
            return object : Detector {
                override fun acceptWaveform(samples: FloatArray) = native.acceptWaveform(samples)
                override fun isEmpty(): Boolean = native.empty()
                override fun front(): SpeechSegment = native.front()
                override fun pop() = native.pop()
                override fun flush() = native.flush()
                override fun close() = native.release()
            }
        }
    }
}
