package dev.aiharness.feature.chat

import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.core.engine.ToolSchema
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ChatToolRegistryFactoryTest {
    @Test fun `built-in duplicates and blank descriptions fail before folding`() {
        val error = assertFailsWith<IllegalStateException> {
            combineChatToolDefinitions(listOf(tool("file_read"), tool("file_read"), tool("empty", " \t")), emptyList())
        }
        assertEquals("Invalid chat tool definitions: duplicates=[file_read], blank=[empty]", error.message)
    }

    @Test fun `only unambiguous MCP names with descriptions survive alongside built-ins`() {
        val builtIn = listOf(tool("meeting_summarize"), tool("meeting_extract_actions"), tool("asr_transcribe"), tool("mcp_add"))
        val remote = listOf(tool("mcp_server_tool"), tool("mcp_server_tool"), tool("mcp_server_empty", " "),
            tool("mcp_add"), tool("todo_create"), tool("mcp_other_tool"))
        assertEquals(builtIn + remote.last(), combineChatToolDefinitions(builtIn, remote))
    }

    @Test fun `translate is the only single-word S8 tool name exception`() {
        assertEquals(listOf(tool("translate").name, tool("semantic_search").name),
            listOf("translate", "semantic_search", "translation", "keyword").filter(::isS8ToolName))
    }

    @Test fun `on-device image tools are visible in the default chat tool set`() {
        // Privacy allowlisting is tested separately; visibility must still reach the model.
        assertTrue("image_generate_local" in ChatDefaultTools.TOOLS)
        assertTrue("image_edit_local" in ChatDefaultTools.TOOLS)
    }

    @Test fun `storage usage and confirmed cache cleanup are visible in default chat`() {
        assertTrue(ChatDefaultTools.TOOLS.containsAll(setOf("app_storage_usage", "app_cache_clear")))
    }

    private fun tool(name: String, description: String = "Test tool") = ToolDefinition(
        schema = ToolSchema(name, description, "{}"), isReadOnly = true,
        executor = ToolExecutor { error("Schema test must not invoke any tool") },
    )
}
