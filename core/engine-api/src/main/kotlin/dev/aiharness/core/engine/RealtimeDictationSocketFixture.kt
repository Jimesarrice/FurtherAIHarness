package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationCoordinator.CaptureHandle
import dev.aiharness.core.engine.SpeechInputEvent.Completed
import dev.aiharness.core.engine.SpeechInputEvent.Final
import dev.aiharness.core.engine.SpeechInputEvent.Partial
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException

/** One fixed synthetic script, driven on a serialized owner. No audio, draft or capture handle escapes. */
class RealtimeDictationSocketFixture(private val timeSource: TimeSource = TimeSource.Monotonic) {
    enum class Progress { Waiting, ReadyForAudio, ReadyToFinish, Completed, Failed }
    enum class Kind { Update, Append, Finish }

    /** Only this fixture can supply the encoder output, once inline for the corresponding operation. */
    sealed interface Outbound {
        val kind: Kind
        fun encode(): String
    }

    private class Encoded(override val kind: Kind, private val json: String) : Outbound {
        override fun encode(): String = json
    }

    private enum class Stage { Created, Updated, Audio, Commit, Preview, Clear, Final, Finish, Ack, Done, Failed }

    private val started = timeSource.markNow()
    private var finishAt: TimeMark? = null
    private var stage = Stage.Created
    private var busy = false
    private var interpreting: Kind? = null
    private var encoded: Outbound? = null
    private val delivery = RealtimeDictationDeliverySession(CAPTURE, timeSource, HANDSHAKE, FINISH)
    private val port = object : RealtimeDictationDeliveryPort {
        override fun observe(handle: CaptureHandle, encodedJson: String): Boolean {
            val kind = interpreting ?: return false
            if (handle !== this@RealtimeDictationSocketFixture.handle || encoded != null) return false
            encoded = Encoded(kind, encodedJson)
            return true // Internal observation only; this is neither a socket enqueue nor provider receipt.
        }

        override fun closed(handle: CaptureHandle) = Unit
    }
    private val handle: CaptureHandle = delivery.begin(port)
    private val id = checkNotNull(delivery.snapshot.id)

    fun tick(): Progress = step {}

    /** The caller must stage inline replies separately and never pass pre-send text as a reply. */
    fun onText(text: String, enqueue: (Outbound) -> Boolean): Progress = step {
        val next = when (stage) {
            Stage.Created -> Stage.Updated.takeIf { text == CREATED }
            Stage.Updated -> Stage.Audio.takeIf { text == UPDATED }
            Stage.Commit -> Stage.Preview.takeIf { text == COMMIT }
            Stage.Preview -> Stage.Clear
            Stage.Clear -> Stage.Final
            Stage.Final -> Stage.Finish
            Stage.Ack -> Stage.Done
            else -> null
        } ?: return@step fail()
        val expected = when (stage) {
            Stage.Preview -> Partial(0, "synthetic", CLOUD)
            Stage.Clear -> Partial(0, "", CLOUD)
            Stage.Final -> Final(0, "fixture final", CLOUD)
            Stage.Ack -> Completed
            else -> null
        }
        val before = delivery.snapshot
        if (stage == Stage.Created) {
            if (!send(Kind.Update, enqueue) { delivery.onFrame(handle, text) }) return@step fail()
        } else {
            delivery.onFrame(handle, text)
        }
        val after = delivery.snapshot
        if (RealtimeDictationEventProjection.project(id, before, after) != expected ||
            (next != Stage.Done && !after.phase.active)
        ) return@step fail()
        // A matched Updated ends the handshake window, but only if it was processed in time.
        if (expired()) return@step fail()
        stage = next
    }

    fun append(enqueue: (Outbound) -> Boolean): Progress = step {
        if (stage != Stage.Audio) return@step
        if (send(Kind.Append, enqueue) { delivery.onFixtureAudio(handle, byteArrayOf(0, 0), "diagnostic-append") }) {
            stage = Stage.Commit
        } else fail()
    }

    fun finish(enqueue: (Outbound) -> Boolean): Progress = step {
        if (stage != Stage.Finish) return@step
        if (send(Kind.Finish, enqueue) { delivery.requestFinish(handle) }) stage = Stage.Ack else fail()
    }

    fun cancel() {
        if (busy) return
        stage = Stage.Failed
        delivery.cancel(handle)
    }

    private inline fun step(action: () -> Unit): Progress {
        if (busy) return Progress.Waiting
        if (stage == Stage.Done || stage == Stage.Failed) return Progress.Failed
        busy = true
        try {
            delivery.tick(handle)
            if (!delivery.snapshot.phase.active || expired()) fail() else action()
            if (stage != Stage.Done && stage != Stage.Failed) {
                delivery.tick(handle)
                if (!delivery.snapshot.phase.active || expired()) fail()
            }
            return when (stage) {
                Stage.Audio -> Progress.ReadyForAudio
                Stage.Finish -> Progress.ReadyToFinish
                Stage.Done -> Progress.Completed
                Stage.Failed -> Progress.Failed
                else -> Progress.Waiting
            }
        } catch (cancelled: CancellationException) {
            fail()
            throw cancelled
        } catch (_: Exception) {
            fail()
            return Progress.Failed
        } finally {
            busy = false
        }
    }

    private inline fun send(kind: Kind, enqueue: (Outbound) -> Boolean, record: () -> Unit): Boolean {
        interpreting = kind
        val frame = try {
            record()
            encoded
        } finally {
            interpreting = null
            encoded = null
        } ?: return false
        if (kind == Kind.Finish) finishAt = timeSource.markNow()
        // Call outside the delivery port. Failure retires the binding before any staged reply is read.
        return !expired() && enqueue(frame)
    }

    // Match DeliverySession policy. This outer check also covers the encoder/transport boundary,
    // and checks the acknowledgment deadline even after DeliverySession consumes its terminal frame.
    private fun expired(): Boolean {
        val elapsed = started.elapsedNow()
        return elapsed >= CAPTURE ||
            ((stage == Stage.Created || stage == Stage.Updated) && elapsed >= HANDSHAKE) ||
            finishAt?.let { it.elapsedNow() >= FINISH } == true
    }

    private fun fail() {
        stage = Stage.Failed
        delivery.onEof(handle)
    }

    private companion object {
        val CAPTURE = 30.seconds
        val HANDSHAKE = 5.seconds
        val FINISH = 5.seconds
        // The non-projecting script steps use the diagnostic's fixed envelopes; projected
        // steps are compared as typed events produced by the actual protocol and draft reducer.
        const val CREATED = """{"type":"session.created","session":{"id":"diagnostic"}}"""
        const val UPDATED = """{"type":"session.updated","session":{"id":"diagnostic"}}"""
        const val COMMIT = """{"type":"input_audio_buffer.committed","item_id":"diagnostic-item","previous_item_id":null}"""
    }
}
