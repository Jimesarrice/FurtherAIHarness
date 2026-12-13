package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationConnection.ControlAction
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Offline JSON encoding for the fixed Qwen-ASR-Realtime control frame shapes.
 * Only the action's type is used. Encoding does not send, authorize delivery, acknowledge an
 * action, check whether it is still current, or grant permission to replay it.
 */
internal object RealtimeDictationControlFrameEncoder {
    private val fixtureEventId = Regex("[A-Za-z0-9_-]{1,32}")

    /** Takes a synthetic fixture ID (local constraint, not a provider limit); invalid IDs return null. */
    fun encode(action: ControlAction, eventId: String): String? {
        if (eventId.length !in 1..32 || !fixtureEventId.matches(eventId)) return null
        return buildJsonObject {
            put("event_id", eventId)
            when (action) {
                is ControlAction.Update -> {
                    put("type", "session.update")
                    // Text-only per the Qwen-ASR-Realtime interaction example. Leave optional
                    // language and VAD tuning unset as allowed by the client events reference.
                    putJsonObject("session") {
                        putJsonArray("modalities") { add("text") }
                        put("input_audio_format", "pcm")
                        put("sample_rate", 16000)
                        putJsonObject("turn_detection") { put("type", "server_vad") }
                    }
                }
                is ControlAction.Finish -> put("type", "session.finish")
            }
        }.toString()
    }
}
