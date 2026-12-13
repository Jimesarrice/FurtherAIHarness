package dev.aiharness.core.engine

import java.util.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Offline JSON encoding of an append frame, independent of connection state or sending. */
internal object RealtimeDictationAudioFrameEncoder {
    private val fixtureEventId = Regex("[A-Za-z0-9_-]{1,32}")

    // 100 ms at 16 kHz mono PCM16; a local fixture bound, not a provider limit.
    private const val MAX_FIXTURE_BYTES = 3200

    /**
     * Expects synthetic headerless 16 kHz mono PCM16LE bytes, exclusively owned by the caller
     * for the duration of this call. Does not verify the format, modify the bytes, or retain the
     * buffer. Returns null for an invalid local fixture length or event ID.
     */
    fun encode(pcm16le: ByteArray, eventId: String): String? {
        if (pcm16le.size !in 2..MAX_FIXTURE_BYTES || pcm16le.size % 2 != 0) return null
        if (eventId.length !in 1..32 || !fixtureEventId.matches(eventId)) return null
        return buildJsonObject {
            put("event_id", eventId)
            put("type", "input_audio_buffer.append")
            put("audio", Base64.getEncoder().encodeToString(pcm16le))
        }.toString()
    }
}
