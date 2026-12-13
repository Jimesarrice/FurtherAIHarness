package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationCoordinator.CaptureHandle
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Unwired, in-memory engine for synthetic fixtures only. It never captures or sends audio. */
internal class RealtimeDictationFixtureSpeechInputEngine(
    created: String,
    updated: String,
    batches: List<AudioBatch>,
    finishResponses: List<String>? = null,
    // As with the delivery session, the clock must be monotonic and must not reenter.
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : SpeechInputEngine {
    /** Constructor input only. The engine retains its own bounded copy of all mutable input. */
    data class AudioBatch(val pcm16le: ByteArray, val eventId: String, val responses: List<String>)

    private val script = Script(created, updated, batches, finishResponses)

    override fun start(): FixtureCapture = FixtureCapture()

    /** Counts only original synchronous port callbacks, never the observed JSON or transcript. */
    data class Observations(val updates: Int = 0, val appends: Int = 0, val finishes: Int = 0, val closes: Int = 0)

    inner class FixtureCapture internal constructor() : SpeechInputEngine.Capture {
        private val monitor = Any()
        private val cancellation = CaptureCancellation()
        private var intent = Intent.LISTEN
        private var claimed = false
        private var ended = false
        private var collecting: Job? = null
        private var run: Run? = null
        private var retired = Observations()

        val observations: Observations get() = synchronized(monitor) { run?.port?.counts ?: retired }

        override val events: Flow<SpeechInputEvent> = flow {
            var downstreamCancellation: CancellationException? = null
            try {
                // The scoped Job has the Flow's context and can be cancelled without touching
                // the caller's Job. Emission stays inline in this scope, not in a launched child.
                coroutineScope {
                    val job = checkNotNull(currentCoroutineContext()[Job])
                    synchronized(monitor) {
                        check(!claimed) { "A fixture capture can only be collected once" }
                        claimed = true
                        collecting = job
                    }
                    try {
                        while (true) {
                            job.ensureActive()
                            val step = synchronized(monitor) { advance() } ?: break
                            val event = step.event ?: continue
                            // Cancel can discard a selected event up until handoff. It cannot
                            // retract one in flight to downstream; Flow also checks the scoped Job.
                            if (synchronized(monitor) { intent == Intent.CANCEL }) break
                            try {
                                emit(event)
                            } catch (e: CancellationException) {
                                if (e !== cancellation) downstreamCancellation = e
                                throw e
                            }
                            if (event == SpeechInputEvent.Completed || event is SpeechInputEvent.Failed) break
                        }
                    } finally {
                        synchronized(monitor) {
                            revoke()
                            collecting = null
                            ended = true
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (e !== cancellation) throw e
                currentCoroutineContext().ensureActive()
                // A scope already cancelling with our reason can report that reason even
                // when downstream threw its own CancellationException during unwinding.
                downstreamCancellation?.let { throw it }
            }
        }

        override suspend fun stop() {
            synchronized(monitor) {
                if (!ended && intent == Intent.LISTEN) intent = Intent.STOP
            }
        }

        override suspend fun cancel() {
            val job = synchronized(monitor) {
                if (ended || intent == Intent.CANCEL) return
                intent = Intent.CANCEL
                revoke()
                collecting
            }
            // Resuming downstream cancellation handlers can execute application code. Never
            // do that under the monitor, and never wait for the callback or collector to exit.
            job?.cancel(cancellation)
        }

        private fun advance(): Step? {
            if (intent == Intent.CANCEL) return null
            val active = run ?: if (intent == Intent.STOP) {
                return Step(SpeechInputEvent.Completed) // No delivery session was created.
            } else {
                return Run(script, timeSource).also { run = it }.startHandshake()
            }
            return active.advance(stopping = intent == Intent.STOP)
        }

        private fun revoke() {
            val active = run ?: return
            active.revoke()
            retired = active.port.counts
            run = null
        }
    }

    private enum class Intent { LISTEN, STOP, CANCEL }
    private enum class Outbound { UPDATE, APPEND, FINISH }
    // Distinct per capture. The field also prevents coroutine stack recovery from copying it.
    private class CaptureCancellation : CancellationException("Fixture capture cancelled") {
        @Suppress("unused") private val identity = Any()
    }
    private class Step(val event: SpeechInputEvent?)

    private class Port : RealtimeDictationDeliveryPort {
        lateinit var original: CaptureHandle
        var expecting: Outbound? = null
        var counts = Observations()
            private set

        override fun observe(handle: CaptureHandle, encodedJson: String): Boolean {
            if (handle !== original || counts.closes != 0) return false
            // Each armed delivery entry point can emit only its corresponding encoded action.
            // Merely calling that entry point does not increment any observation.
            counts = when (expecting) {
                Outbound.UPDATE -> counts.copy(updates = counts.updates + 1)
                Outbound.APPEND -> counts.copy(appends = counts.appends + 1)
                Outbound.FINISH -> counts.copy(finishes = counts.finishes + 1)
                null -> return false
            }
            expecting = null
            return true
        }

        override fun closed(handle: CaptureHandle) {
            check(handle === original)
            counts = counts.copy(closes = counts.closes + 1)
        }
    }

    // All calls (including inline port callbacks) run under the owning capture's monitor.
    private class Run(private val script: Script, timeSource: TimeSource) {
        val port = Port()
        private val delivery = RealtimeDictationDeliverySession(timeSource = timeSource)
        private val handle = delivery.begin(port).also { port.original = it }
        private val id = checkNotNull(delivery.snapshot.id)
        private var responses: Iterator<String>? = null
        private var nextBatch = 0
        private var finishRequested = false
        private var missingObservation = false
        private var drainChecked = false

        fun startHandshake(): Step = admit(Outbound.UPDATE, listOf(script.updated)) {
            delivery.onFrame(handle, script.created)
        }

        fun advance(stopping: Boolean): Step {
            if (missingObservation) return delta { delivery.onEof(handle) }
            responses?.let { if (it.hasNext()) return delta { delivery.onFrame(handle, it.next()) } }
            responses = null
            if (stopping) {
                // Check the real deadline after the admitted tail, even if it was empty.
                if (!drainChecked) {
                    drainChecked = true
                    return delta { delivery.tick(handle) }
                }
                check(delivery.snapshot.phase.active)
                revoke()
                // Local drain only. The raw immediate Stop would instead report a failure.
                return Step(SpeechInputEvent.Completed)
            }
            if (nextBatch < script.batches.size) {
                val batch = script.batches[nextBatch++]
                return admit(Outbound.APPEND, batch.responses) {
                    // The same immutable script can feed several captures concurrently;
                    // give the delivery API its exclusively owned buffer for this call.
                    delivery.onFixtureAudio(handle, batch.pcm16le.copyOf(), batch.eventId)
                }
            }
            if (!finishRequested && script.finishResponses != null) {
                finishRequested = true
                return admit(Outbound.FINISH, script.finishResponses) { delivery.requestFinish(handle) }
            }
            return delta { delivery.onEof(handle) }
        }

        fun revoke() {
            responses = null
            if (delivery.snapshot.phase.active) delta { delivery.cancel(handle) }
        }

        private inline fun admit(outbound: Outbound, tail: List<String>, action: () -> Unit): Step {
            check(port.expecting == null)
            port.expecting = outbound
            return try {
                delta(action).also {
                    if (port.expecting == null) responses = tail.iterator()
                    else if (delivery.snapshot.phase.active) missingObservation = true
                }
            } finally {
                port.expecting = null
            }
        }

        private inline fun delta(action: () -> Unit): Step {
            val before = delivery.snapshot
            action()
            return Step(RealtimeDictationEventProjection.project(id, before, delivery.snapshot))
        }
    }

    private class Script(created: String, updated: String, input: List<AudioBatch>, finish: List<String>?) {
        val created = checkedFrame(created)
        val updated = checkedFrame(updated)
        val batches: List<AudioBatch>
        val finishResponses: List<String>?

        init {
            require(input.size <= MAX_BATCHES) { "Too many synthetic audio batches" }
            var remaining = MAX_FRAMES - 2 // Created and Updated are always reserved.
            fun copyFrames(frames: List<String>): List<String> {
                require(frames.size <= remaining) { "Too many synthetic response frames" }
                remaining -= frames.size
                return frames.map(::checkedFrame)
            }
            batches = input.map { batch ->
                require(batch.pcm16le.size <= MAX_AUDIO_BYTES && batch.eventId.length <= MAX_EVENT_ID_UNITS) {
                    "Synthetic audio batch exceeds the fixture size limit"
                }
                AudioBatch(batch.pcm16le.copyOf(), batch.eventId, copyFrames(batch.responses))
            }
            finishResponses = finish?.let(::copyFrames)
        }

        private fun checkedFrame(frame: String): String {
            require(frame.length <= MAX_FRAME_UNITS) { "Synthetic response frame exceeds the fixture size limit" }
            return frame
        }
    }

    private companion object {
        const val MAX_BATCHES = 64
        const val MAX_FRAMES = 384
        const val MAX_FRAME_UNITS = 16_384
        const val MAX_AUDIO_BYTES = 3_200
        const val MAX_EVENT_ID_UNITS = 32
    }
}
