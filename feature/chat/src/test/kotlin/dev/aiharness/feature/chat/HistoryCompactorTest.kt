package dev.aiharness.feature.chat

import dev.aiharness.core.context.TokenMeter
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.ToolCallRef
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HistoryCompactorTest {

    private val meter = TokenMeter()
    private val compactor = HistoryCompactor(meter)

    @Test
    fun `short history is not compacted`() = runBlocking {
        val messages = listOf(
            ChatMessage(Role.USER, "hi"),
            ChatMessage(Role.ASSISTANT, "hello"),
        )
        val result = compactor.compact(messages, 10_000, null)
        assertFalse(result.compacted)
        assertEquals(messages, result.messages)
    }

    @Test
    fun `long tool result is pruned without summarizer`() = runBlocking {
        val long = "x".repeat(20_000)
        val messages = listOf(
            ChatMessage(Role.USER, "read it"),
            ChatMessage(Role.ASSISTANT, "calling", toolCalls = listOf(ToolCallRef("c1", "read_url", "{}"))),
            ChatMessage(Role.TOOL, long, toolCallId = "c1"),
        )
        val result = compactor.compact(messages, 10_000, null)
        assertTrue(result.compacted)
        val tool = result.messages.first { it.role == Role.TOOL }
        assertTrue(tool.content.length < long.length)
        assertTrue(tool.content.contains("[... tool result middle pruned ...]"))
    }

    @Test
    fun `over budget history is summarized and fits budget`() = runBlocking {
        val messages = buildList {
            add(ChatMessage(Role.USER, "old question"))
            add(ChatMessage(Role.ASSISTANT, "old answer ".repeat(200)))
            add(ChatMessage(Role.USER, "recent question"))
            add(ChatMessage(Role.ASSISTANT, "recent answer"))
            add(ChatMessage(Role.USER, "latest question"))
        }
        val result = compactor.compact(messages, 250, HistoryCompactor.Summarizer { "SUMMARY" })
        assertTrue(result.compacted)
        assertTrue(result.messages.any { it.content.startsWith("[对话摘要]") })
        assertTrue(result.messages.any { it.content.contains("SUMMARY") })
        assertEquals("latest question", result.messages.last().content)
        assertTrue(meter.estimateMessages(result.messages) <= 300)
    }

    @Test
    fun `summarizer failure falls back to deterministic summary`() = runBlocking {
        val messages = listOf(
            ChatMessage(Role.USER, "a".repeat(5_000)),
            ChatMessage(Role.USER, "latest"),
        )
        val result = compactor.compact(messages, 200, HistoryCompactor.Summarizer { null })
        assertTrue(result.compacted)
        assertTrue(result.messages.first().content.contains("USER:"))
        assertEquals("latest", result.messages.last().content)
    }

    @Test
    fun `compactAll summarizes everything except last user`() = runBlocking {
        val messages = listOf(
            ChatMessage(Role.USER, "old"),
            ChatMessage(Role.ASSISTANT, "old answer"),
            ChatMessage(Role.USER, "latest"),
        )
        val result = compactor.compactAll(messages) { "SUMMARY" }
        assertTrue(result.compacted)
        assertEquals(2, result.messages.size)
        assertTrue(result.messages[0].content.contains("SUMMARY"))
        assertEquals("latest", result.messages[1].content)
    }

    @Test
    fun `tool results in retained tail keep their assistant caller`() = runBlocking {
        val messages = listOf(
            ChatMessage(Role.USER, "start"),
            ChatMessage(Role.ASSISTANT, "calling", toolCalls = listOf(ToolCallRef("c1", "doc_read", "{}"))),
            ChatMessage(Role.TOOL, "result ".repeat(500), toolCallId = "c1"),
            ChatMessage(Role.USER, "latest"),
        )
        val result = compactor.compact(messages, 400, HistoryCompactor.Summarizer { "SUMMARY" })
        val firstTool = result.messages.indexOfFirst { it.role == Role.TOOL }
        if (firstTool > 0) {
            assertEquals(Role.ASSISTANT, result.messages[firstTool - 1].role)
            assertTrue(result.messages[firstTool - 1].toolCalls.isNotEmpty())
        }
    }
}
