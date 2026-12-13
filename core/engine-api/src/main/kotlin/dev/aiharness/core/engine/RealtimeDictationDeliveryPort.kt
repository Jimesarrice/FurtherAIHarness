package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationCoordinator.CaptureHandle

/**
 * In-memory observation boundary for already encoded fixture output.
 * Implementations must not send, retry, queue, authorize or transform the JSON. A false
 * result (or an exception) means that the original binding cannot accept this one synchronous
 * observation and is handled as an abnormal EOF by the owner.
 */
internal interface RealtimeDictationDeliveryPort {
    fun observe(handle: CaptureHandle, encodedJson: String): Boolean

    /** Called once after the owner has revoked [handle]. */
    fun closed(handle: CaptureHandle)
}
