package dev.aiharness.core.engine

import kotlinx.coroutines.CancellationException

/**
 * One serialized owner's handshake probe, begun only after claiming Upgrade on the original socket.
 * No speech draft, audio, Finish or reusable provider session is exposed. The caller must bind all
 * text to that socket, keep pre-send text out of the acknowledgement window, and arbitrate a ready
 * result against transport termination before publishing it.
 */
class RealtimeDictationHandshake {
    /** Only this facade produces Updates; encoding exposes just the fixed session.update shape. */
    sealed interface Update {
        fun encode(): String
    }

    enum class Result { Waiting, ProtocolReady, Failed }

    private class FixedUpdate(private val frame: String) : Update {
        override fun encode(): String = frame
    }

    private enum class State { AwaitCreated, Enqueuing, AwaitUpdated, Retired }

    private val connection = RealtimeDictationConnection()
    private val handle = connection.begin()
    private var state = State.AwaitCreated

    /**
     * Process at most one text. The existing strict parser meters even ignored metadata. A true
     * enqueue result is local acceptance only. An inline callback may not drive this facade: the
     * transport must stage the text for a later drive, and discard it on enqueue failure.
     */
    fun onText(text: String, enqueue: (Update) -> Boolean): Result {
        if (state == State.Retired) return Result.Failed
        if (state == State.Enqueuing) return Result.Waiting

        val action = connection.onFrame(handle, text)
        if (connection.snapshot.phase == SpeechInputSession.Phase.FAILED) return finish(Result.Failed)
        if (connection.admitsFixtureAudio(handle)) {
            return finish(if (state == State.AwaitUpdated) Result.ProtocolReady else Result.Failed)
        }
        if (action == null) return Result.Waiting
        check(state == State.AwaitCreated && action.handle === handle)
        val update = FixedUpdate(checkNotNull(RealtimeDictationControlFrameEncoder.encode(action, "dictation_handshake")))
        state = State.Enqueuing
        val accepted = try {
            enqueue(update)
        } catch (cancelled: CancellationException) {
            cancel()
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (!accepted || state != State.Enqueuing) return finish(Result.Failed)
        state = State.AwaitUpdated
        return Result.Waiting
    }

    fun cancel() {
        state = State.Retired
        connection.cancel(handle)
    }

    private fun finish(result: Result): Result {
        cancel()
        return result
    }

    companion object {
        // Mirrors RealtimeDictationProtocol's input cap for application-layer staging, not a
        // network memory limit. The parser still enforces its own size, depth and frame limits.
        const val MAX_TEXT_UNITS = 16_384
    }
}
