package dev.aiharness.device

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ToolCallRef
import dev.aiharness.core.engine.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class MobiInferChatProtocolTest {
    @Test fun reordersParallelResultsAndCarriesToolHistoryWithoutCurrentSchemas() {
        val calls = listOf(ToolCallRef("a", "read", "{\"path\":\"字🚀\"}"), ToolCallRef("b", "clock", "{}"))
        val result = Json.parseToJsonElement(MobiInferChatProtocol.encode(GenerateRequest("qwen4", listOf(
            ChatMessage(Role.USER, "Find the two values"),
            ChatMessage(Role.ASSISTANT, "", toolCalls = calls),
            ChatMessage(Role.TOOL, "second result", toolCallId = "b"),
            ChatMessage(Role.TOOL, "rejected", toolCallId = "a", toolResultIsError = true),
        ))).decodeToString()).jsonObject
        assertTrue(result.getValue("tools").jsonArray.isEmpty())
        val messages = result.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("a", "b"), messages.takeLast(2).map { it.getValue("tool_call_id").jsonPrimitive.content })
        assertTrue(messages[2].getValue("content").jsonPrimitive.content.contains("[工具未成功]"))
        val firstCall = messages[1].getValue("tool_calls").jsonArray[0].jsonObject
        assertEquals(calls[0].argumentsJson, firstCall.getValue("function").jsonObject.getValue("arguments").jsonPrimitive.content)
    }

    @Test fun schemaParametersAreObjects() {
        val encoded = MobiInferChatProtocol.encode(GenerateRequest("qwen4", listOf(ChatMessage(Role.USER, "test")),
            tools = listOf(ToolSchema("clock", "clock", "{\"type\":\"object\"}"))))
        val tool = Json.parseToJsonElement(encoded.decodeToString()).jsonObject.getValue("tools").jsonArray.single().jsonObject
        assertEquals("object", tool.getValue("function").jsonObject.getValue("parameters").jsonObject.getValue("type").jsonPrimitive.content)
    }

    @Test fun deliversOnlyStructuredCallsAfterCompleteGeneration() {
        val stream = MobiInferChatStream(setOf("clock"))
        val text = "<tool_call>display text</tool_call>"
        assertEquals(listOf(StreamChunk.TextDelta(0, text)), stream.onEvent("""{"text":"$text"}""".toByteArray()))
        assertTrue(stream.onEvent("""{"tool_calls":[{"name":"clock","arguments":"{}"}]}""".toByteArray()).isEmpty())
        val finish = stream.finish(limited = false, input = 20, output = 5)
        val call = finish.filterIsInstance<StreamChunk.BlockEnd>().map { it.block }.filterIsInstance<ContentBlock.ToolCall>().single()
        assertEquals("clock", call.name)
        assertEquals("{}", call.argumentsJson)
        assertEquals(StreamChunk.Finish(FinishReason.TOOL_CALLS), finish.last())
    }

    @Test fun rejectsUnadvertisedCallsAndDiscardsLengthLimitedBatches() {
        val calls = """{"tool_calls":[{"name":"clock","arguments":"{}"}]}""".toByteArray()
        assertThrows(IllegalStateException::class.java) { MobiInferChatStream(emptySet()).onEvent(calls) }
        val stream = MobiInferChatStream(setOf("clock"))
        stream.onEvent(calls)
        val finish = stream.finish(limited = true, input = 20, output = 5)
        assertTrue(finish.none { it is StreamChunk.ToolCallDelta })
        assertEquals(StreamChunk.Finish(FinishReason.LENGTH), finish.last())
    }
}
