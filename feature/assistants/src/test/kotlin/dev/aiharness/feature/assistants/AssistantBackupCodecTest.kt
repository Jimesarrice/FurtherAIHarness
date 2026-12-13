package dev.aiharness.feature.assistants

import dev.aiharness.core.data.db.AssistantEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AssistantBackupCodecTest {

    private fun assistant(
        id: String = "a1",
        name: String = "通用助手",
        prompt: String = "你是{{assistant_name}}。",
        model: String? = "m1",
        thinking: String = "medium",
        tools: String = """["calculate","datetime"]""",
        context: Int = 4096,
    ) = AssistantEntity(
        id = id,
        name = name,
        systemPrompt = prompt,
        defaultModelRef = model,
        thinkingLevel = thinking,
        toolSetJson = tools,
        contextLimit = context,
        presetId = "preset-general",
    )

    @Test
    fun roundTripPreservesEditableFields() {
        val json = AssistantBackupCodec.encode(listOf(assistant()))
        val decoded = AssistantBackupCodec.decode(json)

        assertEquals(0, decoded.skipped)
        assertEquals(1, decoded.entries.size)
        val entry = decoded.entries.single()
        assertEquals("通用助手", entry.name)
        assertEquals("你是{{assistant_name}}。", entry.systemPrompt)
        assertEquals("m1", entry.defaultModelRef)
        assertEquals("medium", entry.thinkingLevel)
        assertEquals(listOf("calculate", "datetime"), entry.toolSet)
        assertEquals(4096, entry.contextLimit)
    }

    @Test
    fun invalidRecordsAreSkippedButValidOnesSurvive() {
        val json = """
            {
              "schemaVersion": 1,
              "assistants": [
                {"name": "", "systemPrompt": "x"},
                {"name": "OK", "systemPrompt": "prompt", "contextLimit": 999, "thinkingLevel": "bogus"},
                "not an object"
              ]
            }
        """.trimIndent()

        val decoded = AssistantBackupCodec.decode(json)

        assertEquals(1, decoded.entries.size)
        assertEquals(2, decoded.skipped)
        assertEquals("OK", decoded.entries.single().name)
        assertEquals(1024, decoded.entries.single().contextLimit)
        assertEquals("medium", decoded.entries.single().thinkingLevel)
        assertNull(decoded.entries.single().defaultModelRef)
    }

    @Test
    fun unsupportedVersionIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            AssistantBackupCodec.decode("""{"schemaVersion":99,"assistants":[]}""")
        }
    }

    @Test
    fun malformedToolSetDoesNotBreakExport() {
        val json = AssistantBackupCodec.encode(listOf(assistant(tools = "not-json")))
        val entry = AssistantBackupCodec.decode(json).entries.single()
        assertTrue(entry.toolSet.isEmpty())
    }

    @Test
    fun emptyBackupIsValid() {
        val json = AssistantBackupCodec.encode(emptyList())
        val decoded = AssistantBackupCodec.decode(json)
        assertTrue(decoded.entries.isEmpty())
        assertEquals(0, decoded.skipped)
    }
}
