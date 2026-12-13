package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.ToolCallRef
import dev.aiharness.core.engine.ToolSchema
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 双适配器 tools 装配（R9）：tools 定义注入 + assistant tool_calls/tool_use 序列化。
 * OpenAI tools[].function.parameters / tool_calls；Anthropic tools[].input_schema / content tool_use block。
 */
class AdapterToolsInjectionTest {

    private lateinit var server: MockWebServer
    private val calcSchema = ToolSchema(
        "calculate", "Evaluate math",
        """{"type":"object","properties":{"expression":{"type":"string"}},"required":["expression"]}""",
    )

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private fun openAi() = OpenAiCompatAdapter(OpenAiCompatConfig(baseUrl = server.url("/v1").toString(), chatCompletionsOnly = true))
    private fun anthropic() = AnthropicAdapter(AnthropicConfig(baseUrl = server.url("/v1").toString()))

    private fun openAiSse(): MockResponse = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")

    private fun anthropicSse(): MockResponse = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":5}}}\n\n" +
            "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
            "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n" +
            "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
            "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":1}}\n\n" +
            "data: {\"type\":\"message_stop\"}\n\n"
        )

    private fun reqWithTools() = GenerateRequest(
        model = "m", messages = listOf(ChatMessage(Role.USER, "hi")),
        sampling = SamplingParams(maxTokens = 64), thinkingLevel = ThinkingLevel.OFF,
        tools = listOf(calcSchema),
    )

    private fun reqWithAssistantToolCall() = GenerateRequest(
        model = "m",
        messages = listOf(
            ChatMessage(Role.USER, "hi"),
            ChatMessage(Role.ASSISTANT, "我来算", toolCalls = listOf(ToolCallRef("c1", "calculate", """{"expression":"23*45"}"""))),
            ChatMessage(Role.TOOL, "1035", toolCallId = "c1"),
        ),
        sampling = SamplingParams(maxTokens = 64), thinkingLevel = ThinkingLevel.OFF,
    )

    private fun body(): kotlinx.serialization.json.JsonObject =
        Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject

    @Test
    fun historyOfParameterlessOrRejectedCallsRemainsValidOnBothProtocols() = runTest {
        val args = listOf("", "  null ", "{", "[]")
        val calls = args.mapIndexed { index, raw -> ToolCallRef("status-$index", "device_info", raw) }
        val request = reqWithTools().copy(messages = listOf(
            ChatMessage(Role.USER, "Check device status"),
            ChatMessage(Role.ASSISTANT, "", toolCalls = calls),
        ) + calls.map { ChatMessage(Role.TOOL, "result", toolCallId = it.id) })
        server.enqueue(openAiSse())
        openAi().stream(request).toList()
        val openAiCalls = body()["messages"]!!.jsonArray[1].jsonObject["tool_calls"]!!.jsonArray
        assertEquals(calls.map { it.id }, openAiCalls.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        for (call in openAiCalls) {
            val function = call.jsonObject["function"]!!.jsonObject
            assertEquals("device_info", function["name"]!!.jsonPrimitive.content)
            assertEquals("{}", function["arguments"]!!.jsonPrimitive.content)
        }
        server.enqueue(anthropicSse())
        anthropic().stream(request).toList()
        val anthropicCalls = body()["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
        assertEquals(calls.map { it.id }, anthropicCalls.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        for (call in anthropicCalls) {
            assertEquals("device_info", call.jsonObject["name"]!!.jsonPrimitive.content)
            assertTrue(call.jsonObject["input"]!!.jsonObject.isEmpty())
        }
    }

    // ── OpenAI ──────────────────────────────────────────────────────────────

    @Test
    fun openAiToolsInjected() = runTest {
        server.enqueue(openAiSse())
        openAi().stream(reqWithTools()).toList()
        val tools = body()["tools"]!!.jsonArray
        val fn = tools[0].jsonObject["function"]!!.jsonObject
        assertEquals("calculate", fn["name"]!!.jsonPrimitive.content)
        assertEquals("object", fn["parameters"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("function", tools[0].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun openAiNoToolsOmitted() = runTest {
        server.enqueue(openAiSse())
        openAi().stream(GenerateRequest(model = "m", messages = listOf(ChatMessage(Role.USER, "hi")), thinkingLevel = ThinkingLevel.OFF)).toList()
        assertNull(body()["tools"])
    }

    @Test
    fun openAiAssistantToolCallsSerialized() = runTest {
        server.enqueue(openAiSse())
        openAi().stream(reqWithAssistantToolCall()).toList()
        val msgs = body()["messages"]!!.jsonArray
        val assistant = msgs[1].jsonObject
        val tc = assistant["tool_calls"]!!.jsonArray[0].jsonObject
        assertEquals("c1", tc["id"]!!.jsonPrimitive.content)
        assertEquals("calculate", tc["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("""{"expression":"23*45"}""", tc["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
        // TOOL 结果消息携带 tool_call_id
        assertEquals("c1", msgs[2].jsonObject["tool_call_id"]!!.jsonPrimitive.content)
    }

    // ── Anthropic ───────────────────────────────────────────────────────────

    @Test
    fun anthropicToolsInjected() = runTest {
        server.enqueue(anthropicSse())
        anthropic().stream(reqWithTools()).toList()
        val tools = body()["tools"]!!.jsonArray
        val t = tools[0].jsonObject
        assertEquals("calculate", t["name"]!!.jsonPrimitive.content)
        assertEquals("object", t["input_schema"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun anthropicAssistantToolUseSerialized() = runTest {
        server.enqueue(anthropicSse())
        anthropic().stream(reqWithAssistantToolCall()).toList()
        val msgs = body()["messages"]!!.jsonArray
        // assistant content 为 blocks 数组：text + tool_use
        val content = msgs[1].jsonObject["content"]!!.jsonArray
        val toolUse = content.first { it.jsonObject["type"]!!.jsonPrimitive.content == "tool_use" }.jsonObject
        assertEquals("c1", toolUse["id"]!!.jsonPrimitive.content)
        assertEquals("calculate", toolUse["name"]!!.jsonPrimitive.content)
        assertEquals("23*45", toolUse["input"]!!.jsonObject["expression"]!!.jsonPrimitive.content)
        // TOOL 结果以 user 消息内 tool_result block 回传
        val toolResultMsg = msgs[2].jsonObject
        assertEquals("user", toolResultMsg["role"]!!.jsonPrimitive.content)
        val tr = toolResultMsg["content"]!!.jsonArray[0].jsonObject
        assertEquals("tool_result", tr["type"]!!.jsonPrimitive.content)
        assertEquals("c1", tr["tool_use_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun anthropicNoToolsOmitted() = runTest {
        server.enqueue(anthropicSse())
        anthropic().stream(GenerateRequest(model = "m", messages = listOf(ChatMessage(Role.USER, "hi")), thinkingLevel = ThinkingLevel.OFF)).toList()
        assertNull(body()["tools"])
    }
}