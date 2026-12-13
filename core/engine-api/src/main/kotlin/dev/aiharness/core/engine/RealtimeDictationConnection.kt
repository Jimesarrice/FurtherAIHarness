package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationCoordinator.CaptureHandle

/**
 * Synchronous offline driver for a single serialized owner. Bind the opaque handle from [begin]
 * to its original fixture source; never substitute a newer handle for a delayed notification.
 * The coordinator owns identity checks, protocol state and the draft. There is no transport,
 * callback or queue here. Returned actions are observations of local intent, not sends or
 * authorization to deliver later; real wiring would need its own recipient and race checks.
 */
internal class RealtimeDictationConnection(
    private val coordinator: RealtimeDictationCoordinator = RealtimeDictationCoordinator(),
) {
    sealed class ControlAction(val handle: CaptureHandle) {
        class Update(handle: CaptureHandle) : ControlAction(handle)
        class Finish(handle: CaptureHandle) : ControlAction(handle)
    }

    val snapshot: SpeechInputSession.Snapshot get() = coordinator.state.value

    fun begin(): CaptureHandle = coordinator.begin()

    fun onFrame(handle: CaptureHandle, frame: String): ControlAction.Update? {
        coordinator.onFrame(handle, frame)
        // Intent succeeds only after an accepted created frame, once per original handle.
        return if (coordinator.recordUpdateIntent(handle)) ControlAction.Update(handle) else null
    }

    fun admitsFixtureAudio(handle: CaptureHandle): Boolean = coordinator.admitsFixtureAudio(handle)

    /**
     * Encodes a synthetic PCM fixture only while its original capture is protocol-active.
     * The caller exclusively owns the bytes during this call. The returned JSON is local
     * output only, not send authorization or evidence that later delivery is still valid.
     */
    fun encodeFixtureAudio(handle: CaptureHandle, pcm16le: ByteArray, eventId: String): String? {
        if (!admitsFixtureAudio(handle)) return null
        return RealtimeDictationAudioFrameEncoder.encode(pcm16le, eventId)
    }

    fun requestFinish(handle: CaptureHandle): ControlAction.Finish? =
        if (coordinator.recordFinishIntent(handle)) ControlAction.Finish(handle) else null

    /** A disconnected or failed connection, not an acknowledged protocol end. */
    fun onEof(handle: CaptureHandle) = coordinator.onEof(handle)

    /** A fixture reports an undeliverable action against that action's original binding. */
    fun onControlUndeliverable(action: ControlAction) = onEof(action.handle)

    fun stop(handle: CaptureHandle) = coordinator.stop(handle)

    fun cancel(handle: CaptureHandle) = coordinator.cancel(handle)
}
