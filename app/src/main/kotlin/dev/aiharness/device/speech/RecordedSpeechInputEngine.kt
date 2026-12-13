package dev.aiharness.device.speech

import android.os.SystemClock
import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/** Bounded, single-use PCM capture; inference starts only after releasing the microphone. */
internal class RecordedSpeechInputEngine(
    private val platform: Qwen3AsrPcmPlatform,
    private val assetsReady: suspend () -> Boolean,
    private val withIdleMicrophone: suspend (suspend () -> Unit) -> Boolean,
    private val decodeFinal: suspend (ShortArray) -> SpeechInputEvent,
    private val maxSamples: Int,
    private val captureTimeoutMs: Long,
    private val requireExplicitStop: Boolean = false,
    private val assetsMissingCode: String = "asr_assets_not_ready",
    private val worker: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) : SpeechInputEngine {
    override fun start(): SpeechInputEngine.Capture = Capture()

    private enum class Phase { PENDING, EARLY_STOP, ACTIVE, STOP_REQUESTED, FINALIZING, CANCELLED, ENDED }

    private inner class Capture : SpeechInputEngine.Capture {
        private val lock = Any()
        @Volatile private var phase = Phase.PENDING
        private var collected = false
        private val microphoneReleased = CompletableDeferred<Unit>()
        private var work: Deferred<SpeechInputEvent>? = null

        override val events = flow {
            val initial = synchronized(lock) {
                check(!collected) { "Speech capture can only be collected once" }
                collected = true
                phase.also { if (it == Phase.PENDING) phase = Phase.ACTIVE }
            }
            try {
                val outcome = when (initial) {
                    Phase.EARLY_STOP -> SpeechInputEvent.Completed
                    Phase.CANCELLED -> null
                    else -> runCapture()
                }
                // A host still needs to invalidate its session to ignore already delivered events.
                if (outcome != null && phase != Phase.CANCELLED) {
                    emit(outcome)
                    if (outcome is SpeechInputEvent.Final && phase != Phase.CANCELLED) {
                        emit(SpeechInputEvent.Completed)
                    }
                }
            } finally {
                synchronized(lock) {
                    work = null
                    if (phase != Phase.CANCELLED) phase = Phase.ENDED
                }
            }
        }

        override suspend fun stop() {
            synchronized(lock) {
                when (phase) {
                    Phase.PENDING -> phase = Phase.EARLY_STOP
                    Phase.ACTIVE -> phase = Phase.STOP_REQUESTED
                    else -> Unit
                }
            }
        }

        override suspend fun cancel() {
            val active = synchronized(lock) {
                if (phase != Phase.ENDED) phase = Phase.CANCELLED
                work
            }
            if (active != null) {
                active.cancel()
                // The worker owns cleanup. Wait for microphone release, not in-flight JNI.
                withContext(NonCancellable) { microphoneReleased.await() }
            }
        }

        private suspend fun runCapture(): SpeechInputEvent? = coroutineScope {
            val task = synchronized(lock) {
                if (phase == Phase.CANCELLED) null
                else async(worker, start = CoroutineStart.LAZY) { collectAndDecode() }.also {
                    work = it
                    // Also cover cancellation before dispatch and preflight failure without a recorder.
                    it.invokeOnCompletion { microphoneReleased.complete(Unit) }
                }
            } ?: return@coroutineScope null
            try {
                task.await()
            } catch (e: CancellationException) {
                ensureActive() // Caller/lifecycle cancellation must still propagate.
                if (phase != Phase.CANCELLED) throw e
                null
            }
        }

        private suspend fun collectAndDecode(): SpeechInputEvent {
            val buffer = try {
                if (!platform.hasRecordAudioPermission()) return failed("record_audio_permission_missing")
                if (!assetsReady()) return failed(assetsMissingCode)
                ShortArray(maxSamples)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return failed("capture_failed")
            }
            try {
                val startedAt = nowMs()
                val count = try {
                    var captured = 0
                    val reserved = withIdleMicrophone {
                        checkCaptureActive(startedAt)
                        if (phase != Phase.STOP_REQUESTED) {
                            platform.open().use { recorder ->
                                checkCaptureActive(startedAt)
                                if (phase != Phase.STOP_REQUESTED) {
                                    recorder.start()
                                    captured = readPcm(recorder, buffer, startedAt)
                                }
                            }
                        }
                    }
                    if (!reserved) return failed("microphone_busy")
                    checkCaptureActive(startedAt)
                    captured
                } catch (e: CancellationException) {
                    throw e
                } catch (_: CaptureDeadline) {
                    return failed("capture_timeout")
                } catch (_: SecurityException) {
                    return failed("record_audio_permission_denied")
                } catch (_: Exception) {
                    return failed("capture_failed")
                } finally {
                    microphoneReleased.complete(Unit)
                }
                if (requireExplicitStop && phase != Phase.STOP_REQUESTED) return failed("capture_timeout")
                if (count == 0) return failed("empty_pcm")

                // AudioRecord has been released and the meeting command lock has been dropped.
                // The decoder owns admission, model unloading and native lifetime. The microphone
                // deadline does not bound (or promise to interrupt) that work.
                val pcm = if (count == buffer.size) buffer else buffer.copyOf(count)
                try {
                    checkNotCancelled()
                    synchronized(lock) {
                        // Cancellation before admission must never start decoding.
                        if (phase == Phase.CANCELLED) throw CancellationException()
                        phase = Phase.FINALIZING
                    }
                    return try {
                        decodeFinal(pcm).also { checkNotCancelled() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed("decode_failed")
                    } catch (_: LinkageError) {
                        failed("decode_failed")
                    }
                } finally {
                    if (pcm !== buffer) pcm.fill(0)
                }
            } finally {
                buffer.fill(0)
            }
        }

        private suspend fun readPcm(recorder: Qwen3AsrPcmPlatform.Recorder, buffer: ShortArray, startedAt: Long): Int {
            var count = 0
            while (count < buffer.size) {
                checkCaptureActive(startedAt)
                if (phase == Phase.STOP_REQUESTED) break
                val requested = minOf(READ_CHUNK_SAMPLES, buffer.size - count)
                val read = recorder.read(buffer, count, requested)
                checkCaptureActive(startedAt)
                check(read in 0..requested)
                count += read
                if (count < buffer.size && phase != Phase.STOP_REQUESTED) delay(READ_INTERVAL_MS)
            }
            return count
        }

        private suspend fun checkNotCancelled() {
            currentCoroutineContext().ensureActive()
            if (phase == Phase.CANCELLED) throw CancellationException()
        }

        private suspend fun checkCaptureActive(startedAt: Long) {
            checkNotCancelled()
            if (nowMs() - startedAt >= captureTimeoutMs) throw CaptureDeadline()
        }

    }

    private class CaptureDeadline : RuntimeException()

    private companion object {
        const val READ_CHUNK_SAMPLES = 1024
        const val READ_INTERVAL_MS = 10L
        fun failed(code: String) = SpeechInputEvent.Failed(code)
    }
}
