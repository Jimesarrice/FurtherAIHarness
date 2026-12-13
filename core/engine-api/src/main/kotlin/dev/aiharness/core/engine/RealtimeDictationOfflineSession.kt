package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationConnection.ControlAction
import dev.aiharness.core.engine.RealtimeDictationCoordinator.CaptureHandle

/**
 * Unwired, synchronous fixture entry point for one serialized owner. Use the original capture
 * handle for every notification. Returned JSON is encoding only, not a send, authorization,
 * acknowledgment or permission to replay. Control IDs are fixed fixtures, not unique IDs.
 */
internal class RealtimeDictationOfflineSession {
    private val connection = RealtimeDictationConnection()

    val snapshot: SpeechInputSession.Snapshot get() = connection.snapshot

    fun begin(): CaptureHandle = connection.begin()

    fun onFrame(handle: CaptureHandle, frame: String): String? =
        connection.onFrame(handle, frame)?.let { encodeControl(it, "fixture_update") }

    fun admitsFixtureAudio(handle: CaptureHandle): Boolean = connection.admitsFixtureAudio(handle)

    /** The caller exclusively owns the synthetic bytes during this call. */
    fun encodeFixtureAudio(handle: CaptureHandle, pcm16le: ByteArray, eventId: String): String? =
        connection.encodeFixtureAudio(handle, pcm16le, eventId)

    fun requestFinish(handle: CaptureHandle): String? =
        connection.requestFinish(handle)?.let { encodeControl(it, "fixture_finish") }

    fun stop(handle: CaptureHandle) = connection.stop(handle)
    fun cancel(handle: CaptureHandle) = connection.cancel(handle)
    fun onEof(handle: CaptureHandle) = connection.onEof(handle)

    private fun encodeControl(action: ControlAction, fixtureId: String): String? {
        val encoded = RealtimeDictationControlFrameEncoder.encode(action, fixtureId)
        if (encoded == null) connection.onControlUndeliverable(action)
        return encoded
    }
}
