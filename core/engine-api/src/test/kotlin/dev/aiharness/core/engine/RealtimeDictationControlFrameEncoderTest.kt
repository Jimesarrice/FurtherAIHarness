package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationConnection.ControlAction
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Test

class RealtimeDictationControlFrameEncoderTest {
    @Test
    fun `update encodes only the fixed text PCM server VAD configuration`() {
        val update = ControlAction.Update(RealtimeDictationConnection().begin())
        assertEquals(
            Json.parseToJsonElement(
                """
                {
                  "event_id": "fixture_update",
                  "type": "session.update",
                  "session": {
                    "modalities": ["text"],
                    "input_audio_format": "pcm",
                    "sample_rate": 16000,
                    "turn_detection": {"type": "server_vad"}
                  }
                }
                """.trimIndent(),
            ),
            encodeTree(update, "fixture_update"),
        )
    }

    @Test
    fun `finish encodes only type and event ID`() {
        val finish = ControlAction.Finish(RealtimeDictationConnection().begin())
        assertEquals(
            Json.parseToJsonElement("""{"type":"session.finish","event_id":"fixture_finish"}"""),
            encodeTree(finish, "fixture_finish"),
        )
    }

    @Test
    fun `local event ID bounds apply to both actions without normalization`() {
        val handle = RealtimeDictationConnection().begin()
        val accepted = listOf("7", "Aa0_-".repeat(6) + "Z9")
        val rejected = listOf(
            "", "a".repeat(33), " fixture", "fixture ", "fixture\n", "fixture\u0000",
            "测试", "fixture/one", "fixture.one", "fixture\\", "x\",\"type\":\"session.finish",
        )
        for (action in listOf(ControlAction.Update(handle), ControlAction.Finish(handle))) {
            for (id in accepted) assertEquals(JsonPrimitive(id), encodeTree(action, id)["event_id"])
            for ((index, id) in rejected.withIndex()) {
                assertNull(RealtimeDictationControlFrameEncoder.encode(action, id), "Rejected ID fixture $index")
            }
        }
    }

    @Test
    fun `connection supplies both actions for synchronous in-memory encoding`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.begin()
        val update = assertNotNull(connection.onFrame(handle, """{"type":"session.created","session":{"id":"fixture"}}"""))
        val beforeUpdateEncoding = connection.snapshot
        assertEquals(JsonPrimitive("session.update"), encodeTree(update, "fixture_update")["type"])
        assertSame(beforeUpdateEncoding, connection.snapshot)
        assertNull(connection.requestFinish(handle))

        // Advance only the local fixture, without relating any inbound event_id to an encoded ID.
        assertNull(connection.onFrame(handle, """{"type":"session.updated","session":{"id":"fixture"}}"""))
        val finish = assertNotNull(connection.requestFinish(handle))
        val beforeFinishEncoding = connection.snapshot
        assertEquals(JsonPrimitive("session.finish"), encodeTree(finish, "fixture_finish")["type"])
        assertSame(beforeFinishEncoding, connection.snapshot)
    }

    private fun encodeTree(action: ControlAction, eventId: String): JsonObject =
        Json.parseToJsonElement(assertNotNull(RealtimeDictationControlFrameEncoder.encode(action, eventId))).jsonObject
}
