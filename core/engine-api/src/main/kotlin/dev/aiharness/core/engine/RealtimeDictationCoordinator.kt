package dev.aiharness.core.engine

import kotlinx.coroutines.flow.StateFlow

/**
 * Unwired, in-memory owner of one realtime dictation draft. Call all controls and callbacks on
 * the same serialized owner, without reentering from state observers (which can resume inline).
 * Bind the handle returned by [begin] to its originating source; never look up or substitute a
 * new handle when a callback arrives. This class does not operate any transport.
 */
internal class RealtimeDictationCoordinator(
    private val protocol: RealtimeDictationProtocol = RealtimeDictationProtocol(),
) {
    class CaptureHandle internal constructor()

    private class Binding(
        val handle: CaptureHandle,
        val token: RealtimeDictationResultGate.Token,
        val id: SpeechInputSession.Id,
    )

    private val session = SpeechInputSession()
    val state: StateFlow<SpeechInputSession.Snapshot> = session.state

    private var current: Binding? = null
    private var beginning = false

    /** Revoke and discard the previous active draft before opening a fresh capture. */
    fun begin(): CaptureHandle {
        check(!beginning) { "Cannot reenter realtime dictation begin" }
        beginning = true
        try {
            current?.let { cancel(it.handle) }
            val handle = CaptureHandle()
            val id = checkNotNull(session.begin())
            current = Binding(handle, protocol.begin(), id)
            return handle
        } finally {
            beginning = false
        }
    }

    fun recordUpdateIntent(handle: CaptureHandle): Boolean =
        bindingFor(handle)?.let { protocol.recordUpdateIntent(it.token) } ?: false

    fun admitsFixtureAudio(handle: CaptureHandle): Boolean =
        bindingFor(handle)?.let { protocol.admitsFixtureAudio(it.token) } ?: false

    /** Records intent only. User Stop is separate and never waits for a finish frame. */
    fun recordFinishIntent(handle: CaptureHandle): Boolean =
        bindingFor(handle)?.let { protocol.recordFinishIntent(it.token) } ?: false

    fun onFrame(handle: CaptureHandle, frame: String) {
        val binding = bindingFor(handle) ?: return
        protocol.onFrame(binding.token, frame)?.let { publish(binding, it) }
    }

    fun onEof(handle: CaptureHandle) {
        val binding = bindingFor(handle) ?: return
        protocol.onEof(binding.token)?.let { publish(binding, it) }
    }

    /** Stop immediately, keeping only the finals already accepted by the draft reducer. */
    fun stop(handle: CaptureHandle) {
        val binding = bindingFor(handle) ?: return
        revoke(binding)
        session.onEvent(binding.id, SpeechInputEvent.Failed("realtime_dictation_stopped"))
    }

    /** Cancel an active capture and discard its draft, including any accepted finals. */
    fun cancel(handle: CaptureHandle) {
        val binding = bindingFor(handle) ?: return
        revoke(binding)
        session.cancel(binding.id)
    }

    private fun bindingFor(handle: CaptureHandle) = current?.takeIf { it.handle === handle }

    private fun revoke(binding: Binding) {
        current = null
        protocol.revoke(binding.token)
    }

    private fun publish(binding: Binding, event: SpeechInputEvent) {
        // The protocol has already closed on a terminal event. Retire before notifying observers.
        if (event is SpeechInputEvent.Failed || event == SpeechInputEvent.Completed) current = null
        session.onEvent(binding.id, event)
    }
}
