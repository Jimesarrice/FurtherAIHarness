package dev.aiharness.core.engine

import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class RealtimeDictationAudioFrameEncoderTest {
    @Test
    fun `append encodes exactly three JSON strings and preserves signed PCM sample bytes`() {
        // Signed samples -32768, -1, 0, 32767, in little-endian byte order.
        val pcm = byteArrayOf(0, -128, -1, -1, 0, 0, -1, 127)
        val frame = encodeTree(pcm, "fixture_01-AB")
        assertEquals(
            Json.parseToJsonElement(
                """{"event_id":"fixture_01-AB","type":"input_audio_buffer.append","audio":"AID//wAA/38="}""",
            ),
            frame,
        )
        assertContentEquals(pcm, Base64.getDecoder().decode(audio(frame)))
    }

    @Test
    fun `one PCM sample fits the minimum and uses standard padding`() {
        val pcm = byteArrayOf(0, -128)
        val encoded = audio(encodeTree(pcm))
        assertEquals("AIA=", encoded)
        assertContentEquals(pcm, Base64.getDecoder().decode(encoded))
    }

    @Test
    fun `maximum fixture uses standard Base64 with no line breaks and round trips`() {
        val pcm = ByteArray(3200) { (it * 17 + 3).toByte() }
        val encoded = audio(encodeTree(pcm))
        assertEquals(4268, encoded.length)
        assertTrue(encoded.endsWith('=') && !encoded.endsWith("=="))
        assertFalse(encoded.any(Char::isWhitespace))
        assertContentEquals(pcm, Base64.getDecoder().decode(encoded))
    }

    @Test
    fun `empty incomplete samples and oversize fixtures return null`() {
        for (size in listOf(0, 1, 3, 3199, 3201, 3202)) {
            assertNull(RealtimeDictationAudioFrameEncoder.encode(ByteArray(size), "fixture"), "Fixture byte length $size")
        }
    }

    @Test
    fun `event IDs must be bounded ASCII without normalization`() {
        val pcm = ByteArray(2)
        for (id in listOf("7", "Aa0_-".repeat(6) + "Z9")) {
            assertEquals(JsonPrimitive(id), encodeTree(pcm, id)["event_id"])
        }
        val rejected = listOf(
            "", "a".repeat(33), " fixture", "fixture ", "fixture\n", "fixture\u0000",
            "测试", "９", "fixture/one", "fixture.one", "fixture\\", "x\",\"audio\":\"injected",
        )
        for ((index, id) in rejected.withIndex()) {
            assertNull(RealtimeDictationAudioFrameEncoder.encode(pcm, id), "Rejected ID fixture $index")
        }
    }

    @Test
    fun `encoding leaves caller bytes unchanged and output independent of later edits`() {
        val pcm = byteArrayOf(-5, 0, 4, -128)
        val original = pcm.copyOf()
        val encoded = assertNotNull(RealtimeDictationAudioFrameEncoder.encode(pcm, "fixture"))
        assertContentEquals(original, pcm)
        assertNull(RealtimeDictationAudioFrameEncoder.encode(pcm, "invalid id"))
        assertContentEquals(original, pcm)
        pcm.fill(0)
        assertContentEquals(original, Base64.getDecoder().decode(audio(Json.parseToJsonElement(encoded).jsonObject)))
    }

    private fun encodeTree(pcm: ByteArray, eventId: String = "fixture"): JsonObject =
        Json.parseToJsonElement(assertNotNull(RealtimeDictationAudioFrameEncoder.encode(pcm, eventId))).jsonObject

    private fun audio(frame: JsonObject): String = frame.getValue("audio").jsonPrimitive.content
}
