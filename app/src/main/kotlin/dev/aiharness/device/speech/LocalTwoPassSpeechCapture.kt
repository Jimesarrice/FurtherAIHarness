package dev.aiharness.device.speech

import android.content.Context
import android.os.SystemClock
import dev.aiharness.device.MeetingRecorder
import dev.aiharness.device.speech.LocalStreamingPcmPipeline.InputLifecycle
import dev.aiharness.device.speech.LocalTwoPassPcmPipeline.Result
import dev.aiharness.device.speech.ZipformerStreamingDecoder.Draft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

/**
 * Standalone foreground-only capture. Before collection the host must explicitly authorize both
 * local routes, have RECORD_AUDIO, and verify all three models. [captureAllowed] reflects that
 * explicit selection and current foreground state; [verifiedAssetsReady] checks the host's verified
 * assets (including Qwen). Both checks run on the worker and must not acquire speech/mic locks.
 * The host keeps the assets stable through cleanup, cancels on leaving foreground, and never wraps
 * collection in a speech or mic reservation. This only arbitrates the meeting microphone.
 *
 * Intentionally not a SpeechInputEngine: a session draft has no sentence index. Clear the draft on
 * any terminal/cancellation. Invalidate the host session before cancelling to ignore callbacks
 * already entered. No sentence is sendable until a successful, indivisible Completed batch.
 */
internal class LocalTwoPassSpeechCapture(
    private val platform: Qwen3AsrPcmPlatform,
    private val captureAllowed: () -> Boolean,
    private val verifiedAssetsReady: () -> Boolean,
    private val withIdleMicrophone: suspend (suspend () -> Unit) -> Boolean,
    private val runPipeline: RunPipeline,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) {
    constructor(
        context: Context,
        recorder: MeetingRecorder,
        captureAllowed: () -> Boolean,
        verifiedAssetsReady: () -> Boolean,
        pipeline: LocalTwoPassPcmPipeline,
    ) : this(
        AndroidQwen3AsrPcmPlatform(context, minBufferSamples = ZipformerStreamingDecoder.MAX_CHUNK_SAMPLES),
        captureAllowed, verifiedAssetsReady, recorder::withIdleMicrophone,
        RunPipeline { next, draft, input -> pipeline.run(SAMPLE_RATE, 1, next, draft, input) },
    )

    fun interface RunPipeline {
        suspend fun run(nextChunk: suspend () -> ShortArray?, onDraft: suspend (Draft) -> Unit, input: InputLifecycle): Result
    }

    sealed interface Event {
        /** Replaces the whole provisional session text; empty clears it. Never a final. */
        class SessionDraft(val draft: Draft) : Event
        data class Completed(
            val sentences: List<LocalTwoPassPcmPipeline.FinalSentence>,
            val streamingFinal: String? = null,
        ) : Event
        data class Failed(val code: String) : Event
    }

    fun start(isCurrentPage: suspend () -> Boolean = { true }) = Capture(isCurrentPage)

    private enum class Phase { PENDING, ACTIVE, STOP, CANCELLED, ENDED }

    inner class Capture internal constructor(private val isCurrentPage: suspend () -> Boolean) {
        private suspend fun mayCapture() = captureAllowed() && isCurrentPage()
        private val lock = Any()
        @Volatile private var phase = Phase.PENDING
        private var collected = false
        private var work: Transfer? = null

        /** Completes only after the AudioRecord has started, so the UI can tell preparing from recording. */
        val recordingStarted = CompletableDeferred<Unit>()

        val events = flow {
            val initial = synchronized(lock) {
                check(!collected) { "Speech capture can only be collected once" }
                collected = true
                phase.also { if (it == Phase.PENDING) phase = Phase.ACTIVE }
            }
            try {
                when (initial) {
                    Phase.STOP -> if (phase != Phase.CANCELLED) emit(Event.Completed(emptyList()))
                    Phase.CANCELLED -> Unit
                    else -> coroutineScope {
                        val transfer = Transfer(this)
                        val attached = synchronized(lock) {
                            if (phase == Phase.CANCELLED) false else {
                                work = transfer
                                true
                            }
                        }
                        if (!attached) {
                            transfer.abort()
                            return@coroutineScope
                        }
                        transfer.driver.start()
                        while (true) {
                            val draft = transfer.drafts.receiveCatching().getOrNull() ?: break
                            if (phase != Phase.CANCELLED && transfer.captureFailure == null) emit(Event.SessionDraft(draft))
                        }
                        val terminal = transfer.terminal()
                        if (phase != Phase.CANCELLED) emit(terminal)
                    }
                }
            } finally {
                synchronized(lock) { work = null; phase = Phase.ENDED }
            }
        }

        /** Stops input only. Continue collecting until a terminal event. */
        fun stop() = synchronized(lock) {
            if (phase == Phase.PENDING || phase == Phase.ACTIVE) phase = Phase.STOP
        }

        /** Waits for mic release, not for any JNI already in flight. */
        suspend fun cancel() {
            val transfer = synchronized(lock) {
                if (phase != Phase.ENDED) phase = Phase.CANCELLED
                work
            } ?: return
            transfer.abort()
            withContext(NonCancellable) { transfer.microphoneReleased.await() }
        }

        private inner class Transfer(scope: CoroutineScope) {
            // A full-chunk budget plus one slot reserved for a partial stop tail. Never pause
            // AudioRecord reads behind the decoder: an exhausted budget is loss of continuity.
            private val fullSlots = Semaphore(QUEUE_CHUNKS)
            private val pcm = Channel<ShortArray>(QUEUE_CHUNKS + 1, onUndeliveredElement = { it.fill(0) })
            val drafts = Channel<Draft>(Channel.RENDEZVOUS)
            val microphoneReleased = CompletableDeferred<Unit>()
            @Volatile var captureFailure: String? = null
                private set

            private val producer = scope.launch(worker, start = CoroutineStart.LAZY) { produce() }
            val driver = scope.async(worker, start = CoroutineStart.LAZY) { recognize() }

            init {
                // Also covers cancellation before the producer is ever dispatched.
                producer.invokeOnCompletion { microphoneReleased.complete(Unit) }
                driver.invokeOnCompletion {
                    producer.cancel()
                    pcm.cancel()
                    drafts.close()
                }
            }

            fun abort() {
                producer.cancel()
                driver.cancel()
                pcm.cancel()
                drafts.cancel()
            }

            suspend fun terminal(): Event = try {
                driver.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive() // External collector cancellation propagates.
                Event.Failed(captureFailure ?: "pipeline_failed")
            }

            private suspend fun recognize(): Event {
                var borrowed: ShortArray? = null // Only this coroutine may clear a borrowed chunk.
                var observedEof = false
                var sawPcm = false
                try {
                    if (phase == Phase.STOP) return Event.Completed(emptyList())
                    if (!mayCapture()) return Event.Failed("capture_not_allowed")
                    if (!platform.hasRecordAudioPermission()) return Event.Failed("record_audio_permission_missing")
                    if (!verifiedAssetsReady()) return Event.Failed("asr_assets_not_ready")
                    currentCoroutineContext().ensureActive()
                    if (phase == Phase.STOP) return Event.Completed(emptyList())

                    return when (val result = runPipeline.run(nextChunk = {
                        borrowed?.fill(0)
                        borrowed = null
                        val received = pcm.receiveCatching()
                        received.exceptionOrNull()?.let { throw it }
                        val chunk = received.getOrNull()
                        // No suspensions between transfer from channel and acquisition of ownership.
                        borrowed = chunk
                        if (chunk == null) observedEof = true else {
                            sawPcm = true
                            if (chunk.size == CHUNK_SAMPLES) fullSlots.release()
                        }
                        chunk
                    }, onDraft = { drafts.send(it) }, input = InputLifecycle(
                        start = { producer.start() },
                        release = { producer.cancelAndJoin() },
                    ))) {
                        is Result.Completed -> if (observedEof) Event.Completed(result.sentences) else Event.Failed("pipeline_failed")
                        is Result.StreamingOnlyCompleted -> if (observedEof) {
                            Event.Completed(emptyList(), streamingFinal = result.text)
                        } else Event.Failed("pipeline_failed")
                        is Result.StreamingOnlyFailed -> Event.Failed("streaming_only_finalization_${result.reason.name.lowercase()}")
                        is Result.StreamingFailed -> when (result.reason) {
                            LocalStreamingPcmPipeline.Result.Failure.EMPTY_PCM ->
                                if (observedEof && !sawPcm && phase == Phase.STOP) Event.Completed(emptyList())
                                else Event.Failed("empty_pcm")
                            else -> Event.Failed("streaming_${result.reason.name.lowercase()}")
                        }
                        is Result.InvalidBoundary -> Event.Failed("invalid_boundary")
                        is Result.SentenceTooLong -> Event.Failed("sentence_too_long")
                        is Result.FinalizationFailed -> Event.Failed("finalization_${result.reason.name.lowercase()}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return Event.Failed("pipeline_failed")
                } catch (_: LinkageError) {
                    return Event.Failed("pipeline_failed")
                } finally {
                    borrowed?.fill(0)
                    producer.cancel()
                    pcm.cancel() // Drop only queued or undelivered PCM, never the chunk borrowed by JNI.
                    withContext(NonCancellable) { producer.join() }
                }
            }

            private suspend fun produce() {
                var tail: ShortArray? = null
                try {
                    if (phase != Phase.STOP) {
                        if (!mayCapture()) fail("capture_not_allowed")
                        if (!platform.hasRecordAudioPermission()) fail("record_audio_permission_missing")
                        val beganAt = nowMs()
                        val reserved = withIdleMicrophone {
                            if (!mayCapture()) fail("capture_not_allowed")
                            checkDeadline(beganAt)
                            if (phase == Phase.ACTIVE) platform.open().use { recorder ->
                                if (!mayCapture()) fail("capture_not_allowed")
                                if (!platform.hasRecordAudioPermission()) fail("record_audio_permission_missing")
                                checkDeadline(beganAt)
                                if (phase == Phase.ACTIVE) {
                                    val recordingAt = nowMs()
                                    recorder.start()
                                    recordingStarted.complete(Unit)
                                    tail = record(recorder, beganAt, recordingAt)
                                }
                            }
                        }
                        if (!reserved) fail("microphone_busy")
                    }
                    // Crucially: close AudioRecord AND leave withIdleMicrophone before EOF.
                    microphoneReleased.complete(Unit)
                    tail?.let { publish(it); tail = null }
                    pcm.close()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    failInput("capture_failed")
                } catch (e: CaptureFailure) {
                    failInput(e.code)
                } catch (_: SecurityException) {
                    failInput("record_audio_permission_denied")
                } catch (_: Exception) {
                    failInput("capture_failed")
                } catch (_: LinkageError) {
                    failInput("capture_failed")
                } finally {
                    tail?.fill(0)
                }
            }

            private fun failInput(code: String) {
                captureFailure = code
                driver.cancel() // Abort, not EOF, even if the driver is blocked on a draft or pull.
                pcm.cancel()
                drafts.cancel()
            }

            /** Owns/clears the scratch buffer. Returns an owned copy of any partial stop tail. */
            private suspend fun record(
                recorder: Qwen3AsrPcmPlatform.Recorder,
                beganAt: Long,
                recordingAt: Long,
            ): ShortArray? {
                // AudioRecord's read result does not prove there was no overrun. Fail conservatively
                // on scheduling gaps or a sustained sample deficit rather than joining suspect PCM.
                val halfBufferMs = recorder.bufferCapacitySamples * 1000L / (2 * SAMPLE_RATE)
                val maxGapMs = minOf(100L, halfBufferMs)
                val maxLagMs = minOf(250L, halfBufferMs)
                if (maxGapMs <= POLL_MS) fail("capture_discontinuity")
                val scratch = ShortArray(CHUNK_SAMPLES)
                var used = 0
                var captured = 0
                var previousRead = recordingAt
                try {
                    while (captured < MAX_SAMPLES) {
                        val before = checkDeadline(beganAt)
                        if (before - previousRead >= maxGapMs ||
                            before - recordingAt - captured * 1000L / SAMPLE_RATE > maxLagMs
                        ) fail("capture_discontinuity")
                        if (phase == Phase.STOP) break
                        val request = minOf(scratch.size - used, MAX_SAMPLES - captured)
                        val count = recorder.read(scratch, used, request)
                        val after = checkDeadline(beganAt)
                        if (count !in 0..request) fail("capture_failed")
                        used += count
                        captured += count
                        if (after - previousRead >= maxGapMs || after - recordingAt - captured * 1000L / SAMPLE_RATE > maxLagMs) {
                            fail("capture_discontinuity")
                        }
                        previousRead = before
                        if (used == scratch.size) {
                            if (!fullSlots.tryAcquire()) fail("consumer_too_slow")
                            publish(scratch.copyOf())
                            used = 0
                        }
                        // If the request filled, promptly drain any AudioRecord backlog.
                        if (count < request && phase != Phase.STOP) delay(POLL_MS)
                    }
                    return if (used == 0) null else scratch.copyOf(used)
                } finally {
                    scratch.fill(0)
                }
            }

            private fun publish(chunk: ShortArray) {
                if (pcm.trySend(chunk).isFailure) {
                    chunk.fill(0) // trySend did not transfer ownership (no undelivered callback).
                    throw CancellationException()
                }
            }

            private suspend fun checkDeadline(beganAt: Long): Long {
                currentCoroutineContext().ensureActive()
                val now = nowMs()
                if (now - beganAt >= CAPTURE_MS) fail("capture_timeout")
                return now
            }
        }
    }

    private class CaptureFailure(val code: String) : RuntimeException()

    private companion object {
        const val SAMPLE_RATE = ZipformerStreamingDecoder.SAMPLE_RATE_HZ
        const val MAX_SAMPLES = ZipformerStreamingDecoder.MAX_SESSION_SAMPLES
        const val CHUNK_SAMPLES = SAMPLE_RATE / 10
        const val QUEUE_CHUNKS = 8
        const val POLL_MS = 5L
        const val CAPTURE_MS = 32_000L // Capture only (30 seconds of samples + startup margin).
        fun fail(code: String): Nothing = throw CaptureFailure(code)
    }
}
