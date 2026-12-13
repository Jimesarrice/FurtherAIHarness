package dev.aiharness.device.speech

import android.os.SystemClock
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.CloudDictationRequestHandoff.Companion.MAX_PCM_BYTES
import dev.aiharness.device.TwoPassAssetsUnavailable
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class CloudCaptureFailure(val code: String) : RuntimeException()

/** The owner can revoke synchronously without ever waiting for the native worker. */
internal class CloudMicStartAdmission {
    private enum class State { PENDING, COMMITTED, REVOKED }
    private val state = AtomicReference(State.PENDING)

    fun revoke() { state.set(State.REVOKED) }

    fun ensureNotRevoked() {
        if (state.get() == State.REVOKED) throw CancellationException("Cloud microphone admission revoked")
    }

    // The winning CAS is the irrevocable decision to enter native start. Revocation that
    // wins first prevents it. A committed JNI call cannot be interrupted; the worker must
    // check again on return and close without reading if the attempt was revoked.
    fun commitStart() {
        if (!state.compareAndSet(State.PENDING, State.COMMITTED)) {
            throw CancellationException("Cloud microphone start not admitted")
        }
    }
}

/** Installed Silero only. This code never turns stop/cancel/limits into VAD EOF. */
internal class CloudDictationPcmCapture(
    private val platform: Qwen3AsrPcmPlatform,
    private val withVad: suspend (suspend (File) -> Unit) -> TwoPassAssetsUnavailable?,
    private val withMic: suspend (suspend () -> Unit) -> Boolean,
    private val segmenter: (File) -> SileroVadSegmenter,
    private val reserveInference: suspend (suspend () -> Unit) -> Boolean = { action ->
        LocalInferenceGuard.tryWithDeferredExclusive { action(); true } == true
    },
    private val worker: CoroutineDispatcher = Dispatchers.IO,
    private val ownerThread: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    suspend fun run(
        isCurrent: () -> Boolean,
        authorizeMic: suspend () -> Boolean,
        admission: CloudMicStartAdmission,
        offerPcm: (ByteArray) -> Boolean,
    ) {
        checkAllowed(isCurrent)
        val assets = withVad { model ->
            checkAllowed(isCurrent)
            if (!authorizeMic()) fail("cloud_recipient_changed")
            checkAllowed(isCurrent)
            val hasMic = withMic {
                checkAllowed(isCurrent)
                val admitted = reserveInference {
                    checkAllowed(isCurrent)
                    withContext(worker) {
                        segmenter(model).withSession { vad ->
                            withContext(ownerThread) { checkAllowed(isCurrent) }
                            platform.open().use { mic ->
                                // A blocking open/JNI may have returned after revocation.
                                withContext(ownerThread) { checkCurrent(isCurrent) }
                                if (!platform.hasRecordAudioPermission()) fail("record_audio_permission_missing")
                                val started = clock()
                                ensureActive()
                                admission.commitStart()
                                mic.start()
                                ensureActive()
                                admission.ensureNotRevoked()
                                withContext(ownerThread) { checkCurrent(isCurrent) }
                                record(mic, vad, started, admission, offerPcm)
                            }
                        }
                    }
                }
                if (!admitted) fail("cloud_inference_busy")
            }
            if (!hasMic) fail("microphone_busy")
        }
        when (assets) {
            TwoPassAssetsUnavailable.BUSY -> fail("cloud_assets_busy")
            TwoPassAssetsUnavailable.NOT_READY -> fail("cloud_assets_not_ready")
            null -> Unit
        }
    }

    private suspend fun record(
        mic: Qwen3AsrPcmPlatform.Recorder,
        vad: SileroVadSegmenter.Session,
        started: Long,
        admission: CloudMicStartAdmission,
        offerPcm: (ByteArray) -> Boolean,
    ) {
        // Continuity check follows the existing foreground PCM reader: Android has no reliable
        // overrun bit. Reject a scheduling gap or sustained lag, never splice suspect samples.
        val halfBufferMs = mic.bufferCapacitySamples * 1_000L / (2 * RATE)
        val maxGap = minOf(100L, halfBufferMs)
        val maxLag = minOf(250L, halfBufferMs)
        if (maxGap <= POLL_MS) fail("cloud_discontinuity")
        val pcm = ShortArray(MAX_SAMPLES)
        val chunk = ShortArray(CHUNK)
        var samples = 0
        var used = 0
        var erased = 0
        var previousRead = started
        fun checkTime(now: Long) {
            if (now - started >= CAPTURE_MS) fail("cloud_session_limit")
            if (now - previousRead >= maxGap || now - started - samples * 1_000L / RATE > maxLag) {
                fail("cloud_discontinuity")
            }
        }
        try {
            while (samples < MAX_SAMPLES) {
                currentCoroutineContext().ensureActive()
                if (!platform.hasRecordAudioPermission()) fail("record_audio_permission_missing")
                val before = clock()
                checkTime(before)
                val requested = minOf(CHUNK - used, MAX_SAMPLES - samples)
                currentCoroutineContext().ensureActive()
                admission.ensureNotRevoked()
                val read = mic.read(chunk, used, requested)
                currentCoroutineContext().ensureActive()
                admission.ensureNotRevoked()
                if (read !in 0..requested) fail("cloud_capture_failed")
                if (read > 0) chunk.copyInto(pcm, samples, used, used + read)
                used += read
                samples += read
                checkTime(clock())
                previousRead = before
                if (used == CHUNK) {
                    val outcome = vad.accept(chunk) { span ->
                        currentCoroutineContext().ensureActive()
                        admission.ensureNotRevoked()
                        val bytes = cloudUtterance(pcm, erased, samples, span)
                        pcm.fill(0, erased, span.endSampleExclusive)
                        erased = span.endSampleExclusive
                        // Ownership transfers only to a live rendezvous receiver, never a queue.
                        if (!offerPcm(bytes)) {
                            bytes.fill(0)
                            fail("cloud_backpressure")
                        }
                    }
                    if (outcome != null) fail("cloud_capture_failed")
                    chunk.fill(0)
                    used = 0
                }
                if (read < requested) delay(POLL_MS)
            }
            fail("cloud_session_limit")
        } finally {
            chunk.fill(0)
            pcm.fill(0)
        }
    }

    private suspend fun checkCurrent(isCurrent: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) throw CancellationException("Cloud dictation page no longer current")
    }

    private suspend fun checkAllowed(isCurrent: () -> Boolean) {
        checkCurrent(isCurrent)
        if (!platform.hasRecordAudioPermission()) fail("record_audio_permission_missing")
    }

    private companion object {
        const val RATE = SileroVadSegmenter.SAMPLE_RATE_HZ
        const val CHUNK = RATE / 10
        const val MAX_SAMPLES = RATE * 30
        const val CAPTURE_MS = 32_000L
        const val POLL_MS = 5L
        fun fail(code: String): Nothing = throw CloudCaptureFailure(code)
    }
}

/** Exact bounded half-open VAD interval, 16 kHz mono signed PCM16 little-endian. */
internal fun cloudUtterance(
    pcm: ShortArray, erased: Int, captured: Int, span: SileroVadSegmenter.Boundary,
): ByteArray {
    val start = span.startSample
    val end = span.endSampleExclusive
    if (start < erased || end <= start || end > captured || end > pcm.size) throw CloudCaptureFailure("cloud_capture_failed")
    if (end - start > MAX_PCM_BYTES / 2) throw CloudCaptureFailure("cloud_utterance_too_long")
    return ByteArray((end - start) * 2).also { out ->
        for (i in start until end) {
            val value = pcm[i].toInt()
            out[(i - start) * 2] = value.toByte()
            out[(i - start) * 2 + 1] = (value shr 8).toByte()
        }
    }
}
