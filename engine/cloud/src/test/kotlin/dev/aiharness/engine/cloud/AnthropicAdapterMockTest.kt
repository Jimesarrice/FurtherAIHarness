package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.TokenUsage
import dev.aiharness.core.engine.ToolCallRef
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Anthropic 适配器行为矩阵（MockWebServer，离线可复跑）。
 * 镜像 [OpenAiAdapterMockTest]，但用 Anthropic 协议形态：
 * SSE 事件 message_start→content_block_start/delta/stop→message_delta→message_stop（非 [DONE]）、
 * x-api-key + anthropic-version、system 顶层、思考 budget/adaptive 双形态、usage input/output + cache_*、529 过载。
 * 真实端到端另见 [AnthropicEndToEndTest]（可达时）。
 */
class AnthropicAdapterMockTest {

    private lateinit var server: MockWebServer
    private lateinit var adapter: AnthropicAdapter

    private val key = "sk-ant-SECRET-123"

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
        adapter = AnthropicAdapter(
            AnthropicConfig(
                baseUrl = server.url("/v1").toString(),
                apiKeyProvider = { key },
                thinkingForm = AnthropicThinkingForm.ADAPTIVE,
            )
        )
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private fun budgetAdapter() = AnthropicAdapter(
        AnthropicConfig(
            baseUrl = server.url("/v1").toString(),
            apiKeyProvider = { key },
            thinkingForm = AnthropicThinkingForm.BUDGET,
        )
    )

    private fun request(
        thinking: ThinkingLevel = ThinkingLevel.MEDIUM,
        images: List<String> = emptyList(),
        messages: List<ChatMessage> = listOf(ChatMessage(Role.USER, "hi")),
        maxTokens: Int = 64,
    ) = GenerateRequest(
        model = "claude-test",
        messages = messages,
        sampling = SamplingParams(maxTokens = maxTokens),
        thinkingLevel = thinking,
        imagePaths = images,
    )

    private fun sse(vararg payloads: String): String =
        payloads.joinToString("") { "data: $it\n\n" }

    /** 带 event: 行（Anthropic 真实形态），验证 SseReader 忽略 event 行、按 data 内 type 派发。 */
    private fun sseWithEvents(vararg pairs: Pair<String, String>): String =
        pairs.joinToString("") { (e, d) -> "event: $e\ndata: $d\n\n" }

    private fun sseResponse(body: String): MockResponse =
        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)

    private fun errBody(code: Int): String =
        """{"type":"error","error":{"type":"api_error","message":"e$code"}}"""

    // 一组完整文本流事件（input=10 / output=2）
    private fun textEvents(): String = sse(
        """{"type":"message_start","message":{"id":"msg_1","role":"assistant","content":[],"stop_reason":null,"usage":{"input_tokens":10,"output_tokens":1}}}""",
        """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"你"}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"好"}}""",
        """{"type":"content_block_stop","index":0}""",
        """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":2}}""",
        """{"type":"message_stop"}""",
    )

    // ── 模型发现 ────────────────────────────────────────────────────────────

    @Test
    fun listModelsParsesAndSendsAuth() = runTest {
        server.enqueue(
            MockResponse().setBody("""{"data":[{"id":"claude-opus-4","display_name":"Claude Opus 4"},{"id":"claude-sonnet-4"}],"has_more":false}""")
        )
        val models = adapter.listModels()
        assertEquals(listOf(RemoteModel("claude-opus-4", "Claude Opus 4"), RemoteModel("claude-sonnet-4", null)), models)
        val recorded = server.takeRequest()
        assertEquals("/v1/models?limit=1000", recorded.path)
        assertEquals(key, recorded.getHeader("x-api-key"))
        assertEquals("2023-06-01", recorded.getHeader("anthropic-version"))
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test
    fun listModels401MapsAuth() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody(errBody(401)))
        val ex = runCatching { adapter.listModels() }.exceptionOrNull()
        assertIs<AnthropicException>(ex)
        assertEquals(LlmErrorCode.AUTH, ex.failure.code)
        assertEquals(401, ex.failure.rawStatus)
    }

    @Test
    fun listModelsNetworkFailure() = runTest {
        val url = server.url("/v1").toString()
        server.shutdown()
        val dead = AnthropicAdapter(AnthropicConfig(baseUrl = url))
        val ex = runCatching { dead.listModels() }.exceptionOrNull()
        assertIs<AnthropicException>(ex)
        assertEquals(LlmErrorCode.NETWORK, ex.failure.code)
        assertTrue(ex.failure.retryable)
    }

    // ── token 计量 ──────────────────────────────────────────────────────────

    @Test
    fun countTokensParsesInput() = runTest {
        server.enqueue(MockResponse().setBody("""{"input_tokens":42}"""))
        val n = adapter.countTokens(request())
        assertEquals(42, n)
        val recorded = server.takeRequest()
        assertEquals("/v1/messages/count_tokens", recorded.path)
        assertEquals(key, recorded.getHeader("x-api-key"))
    }

    // ── 流式：正文块生命周期 ────────────────────────────────────────────────

    @Test
    fun textStreamBlockLifecycle() = runTest {
        server.enqueue(sseResponse(textEvents()))
        val chunks = adapter.stream(request()).toList()
        assertEquals(
            listOf(
                StreamChunk.BlockStart(0, BlockType.TEXT),
                StreamChunk.TextDelta(0, "你"),
                StreamChunk.TextDelta(0, "好"),
                StreamChunk.BlockEnd(0, ContentBlock.Text("你好")),
                StreamChunk.Usage(TokenUsage(inputTokens = 10, outputTokens = 2)),
                StreamChunk.Finish(FinishReason.STOP),
            ),
            chunks,
        )
    }

    @Test
    fun eventLinesIgnoredDispatchByJsonType() = runTest {
        // 与 textEvents 等价，但每条带 event: 行 —— 证明复用 SseReader 不依赖 event 名。
        server.enqueue(
            sseResponse(
                sseWithEvents(
                    "message_start" to """{"type":"message_start","message":{"usage":{"input_tokens":10}}}""",
                    "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                    "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"x"}}""",
                    "content_block_stop" to """{"type":"content_block_stop","index":0}""",
                    "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
                    "message_stop" to """{"type":"message_stop"}""",
                )
            )
        )
        val chunks = adapter.stream(request()).toList()
        assertEquals(StreamChunk.BlockStart(0, BlockType.TEXT), chunks.first())
        assertTrue(chunks.contains(StreamChunk.TextDelta(0, "x")))
        assertEquals(StreamChunk.Finish(FinishReason.STOP), chunks.last())
    }

    @Test
    fun finishMaxTokensMapsLength() = runTest {
        server.enqueue(
            sseResponse(
                sse(
                    """{"type":"message_start","message":{"usage":{"input_tokens":3}}}""",
                    """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"x"}}""",
                    """{"type":"content_block_stop","index":0}""",
                    """{"type":"message_delta","delta":{"stop_reason":"max_tokens"},"usage":{"output_tokens":64}}""",
                    """{"type":"message_stop"}""",
                )
            )
        )
        val chunks = adapter.stream(request()).toList()
        assertEquals(StreamChunk.Finish(FinishReason.LENGTH), chunks.last())
    }

    // ── 流式：思考块（thinking_delta → ReasoningDelta）────────────────────────

    @Test
    fun thinkingThenTextOrdering() = runTest {
        server.enqueue(
            sseResponse(
                sse(
                    """{"type":"message_start","message":{"usage":{"input_tokens":8}}}""",
                    """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Think"}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"ing"}}""",
                    """{"type":"content_block_stop","index":0}""",
                    """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
                    """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"答"}}""",
                    """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"案"}}""",
                    """{"type":"content_block_stop","index":1}""",
                    """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":20}}""",
                    """{"type":"message_stop"}""",
                )
            )
        )
        val chunks = adapter.stream(request()).toList()
        assertEquals(
            listOf(
                StreamChunk.BlockStart(0, BlockType.REASONING),
                StreamChunk.ReasoningDelta(0, "Think"),
                StreamChunk.ReasoningDelta(0, "ing"),
                StreamChunk.BlockEnd(0, ContentBlock.Reasoning("Thinking")),
                StreamChunk.BlockStart(1, BlockType.TEXT),
                StreamChunk.TextDelta(1, "答"),
                StreamChunk.TextDelta(1, "案"),
                StreamChunk.BlockEnd(1, ContentBlock.Text("答案")),
                StreamChunk.Usage(TokenUsage(inputTokens = 8, outputTokens = 20)),
                StreamChunk.Finish(FinishReason.STOP),
            ),
            chunks,
        )
    }

    @Test
    fun redactedThinkingMapsReasoningBlock() = runTest {
        server.enqueue(
            sseResponse(
                sse(
                    """{"type":"message_start","message":{"usage":{"input_tokens":4}}}""",
                    """{"type":"content_block_start","index":0,"content_block":{"type":"redacted_thinking","data":"xxx"}}""",
                    """{"type":"content_block_stop","index":0}""",
                    """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
                    """{"type":"message_stop"}""",
                )
            )
        )
        val chunks = adapter.stream(request()).toList()
        assertEquals(StreamChunk.BlockStart(0, BlockType.REASONING), chunks.first())
        assertTrue(chunks.any { it is StreamChunk.BlockEnd && it.block is ContentBlock.Reasoning })
    }

    // ── 流式：工具调用块（input_json_delta → ToolCallDelta）──────────────────

    @Test
    fun toolCallDeltasAggregated() = runTest {
        server.enqueue(
            sseResponse(
                sse(
                    """{"type":"message_start","message":{"usage":{"input_tokens":12}}}""",
                    """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"get_weather","input":{}}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"city\":"}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"\"北京\"}"}}""",
                    """{"type":"content_block_stop","index":0}""",
                    """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":15}}""",
                    """{"type":"message_stop"}""",
                )
            )
        )
        val chunks = adapter.stream(request()).toList()
        assertEquals(
            listOf(
                StreamChunk.BlockStart(0, BlockType.TOOL_CALL),
                StreamChunk.ToolCallDelta(0, "toolu_1", "get_weather", "{\"city\":"),
                StreamChunk.ToolCallDelta(0, "toolu_1", null, "\"北京\"}"),
                StreamChunk.BlockEnd(0, ContentBlock.ToolCall("toolu_1", "get_weather", "{\"city\":\"北京\"}")),
                StreamChunk.Usage(TokenUsage(inputTokens = 12, outputTokens = 15)),
                StreamChunk.Finish(FinishReason.TOOL_CALLS),
            ),
            chunks,
        )
    }

    // ── 用量归一（Anthropic input 不含缓存，与 OpenAI 口径不同）──────────────

    @Test
    fun usageKeepsInputSeparateFromCache() = runTest {
        server.enqueue(
            sseResponse(
                sse(
                    """{"type":"message_start","message":{"usage":{"input_tokens":100,"cache_read_input_tokens":20,"cache_creation_input_tokens":5}}}""",
                    """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"x"}}""",
                    """{"type":"content_block_stop","index":0}""",
                    """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":50}}""",
                    """{"type":"message_stop"}""",
                )
            )
        )
        val chunks = adapter.stream(request()).toList()
        val usage = chunks.filterIsInstance<StreamChunk.Usage>().single()
        // Anthropic input_tokens 已不含缓存 → 不做减法（区别于 OpenAI prompt_tokens 含 cached）
        assertEquals(100, usage.usage.inputTokens)
        assertEquals(50, usage.usage.outputTokens)
        assertEquals(0, usage.usage.reasoningTokens)
        assertEquals(20, usage.usage.cacheReadTokens)
        assertEquals(5, usage.usage.cacheWriteTokens)
    }

    @Test fun signedThinkingAndToolInputAreReplayedOnTheSameAdapter() = runTest {
        server.enqueue(sseResponse(sse(
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"plan"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"signed"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"redacted_thinking","data":"opaque"}}""",
            """{"type":"content_block_stop","index":1}""",
            """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_replay","name":"get_weather","input":{}}}""",
            """{"type":"content_block_stop","index":2}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""",
            """{"type":"message_stop"}""",
        )))
        server.enqueue(sseResponse(textEvents()))
        val first = request().copy(sessionId = "tool-replay")
        val chunks = adapter.stream(first).toList()
        assertTrue(chunks.contains(StreamChunk.BlockEnd(2, ContentBlock.ToolCall("toolu_replay", "get_weather", "{}"))))
        val followUp = first.copy(messages = first.messages + listOf(
            ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCallRef("toolu_replay", "get_weather", "{}"))),
            ChatMessage(Role.TOOL, "unavailable", toolCallId = "toolu_replay", toolResultIsError = true),
        ))
        assertEquals(StreamChunk.Finish(FinishReason.STOP), adapter.stream(followUp).toList().last())
        server.takeRequest()
        val messages = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.getValue("messages").jsonArray
        val blocks = messages[1].jsonObject.getValue("content").jsonArray.map { it.jsonObject }
        assertEquals(listOf("thinking", "redacted_thinking", "tool_use"), blocks.map { it.getValue("type").jsonPrimitive.content })
        assertEquals("signed", blocks[0].getValue("signature").jsonPrimitive.content)
        assertEquals("plan", blocks[0].getValue("thinking").jsonPrimitive.content)
        assertEquals("opaque", blocks[1].getValue("data").jsonPrimitive.content)
        val result = messages[2].jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals("toolu_replay", result.getValue("tool_use_id").jsonPrimitive.content)
        assertTrue(result.getValue("is_error").jsonPrimitive.boolean)
    }

    @Test fun outputCapDoesNotPublishTruncatedToolCalls() = runTest {
        server.enqueue(sseResponse(sse(
            """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_partial","name":"get_weather","input":{}}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"message_delta","delta":{"stop_reason":"max_tokens"}}""",
            """{"type":"message_stop"}""",
        )))
        val chunks = adapter.stream(request()).toList()
        assertEquals(StreamChunk.Finish(FinishReason.LENGTH), chunks.last())
        assertTrue(chunks.none { it is StreamChunk.BlockEnd && it.block is ContentBlock.ToolCall })
    }

    // ── 错误归一化：HTTP 状态码 ─────────────────────────────────────────────

    private fun assertHttpError(code: Int, expected: LlmErrorCode, retryable: Boolean = false) {
        runTest {
            server.enqueue(MockResponse().setResponseCode(code).setBody(errBody(code)))
            val chunks = adapter.stream(request()).toList()
            val err = chunks.filterIsInstance<StreamChunk.Error>().single()
            assertEquals(expected, err.failure.code)
            assertEquals(code, err.failure.rawStatus)
            assertEquals(retryable, err.failure.retryable)
            assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
        }
    }

    @Test fun http401() = assertHttpError(401, LlmErrorCode.AUTH)
    @Test fun http403() = assertHttpError(403, LlmErrorCode.AUTH)
    @Test fun http404() = assertHttpError(404, LlmErrorCode.MODEL_NOT_FOUND)
    @Test fun http429() = assertHttpError(429, LlmErrorCode.RATE_LIMIT, retryable = true)
    @Test fun http529() = assertHttpError(529, LlmErrorCode.SERVER, retryable = true)
    @Test fun http400() = assertHttpError(400, LlmErrorCode.INVALID_REQUEST)
    @Test fun http422() = assertHttpError(422, LlmErrorCode.INVALID_REQUEST)
    @Test fun http500() = assertHttpError(500, LlmErrorCode.SERVER, retryable = true)

    // ── 错误归一化：SSE error 事件（按 error.type）──────────────────────────

    private fun assertSseError(errType: String, expected: LlmErrorCode, retryable: Boolean = false) {
        runTest {
            server.enqueue(sseResponse(sse("""{"type":"error","error":{"type":"$errType","message":"boom"}}""")))
            val chunks = adapter.stream(request()).toList()
            val err = chunks.filterIsInstance<StreamChunk.Error>().single()
            assertEquals(expected, err.failure.code)
            assertEquals(retryable, err.failure.retryable)
            assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
        }
    }

    @Test fun sseErrorOverloaded() = assertSseError("overloaded_error", LlmErrorCode.SERVER, retryable = true)
    @Test fun sseErrorRateLimit() = assertSseError("rate_limit_error", LlmErrorCode.RATE_LIMIT, retryable = true)
    @Test fun sseErrorInvalidRequest() = assertSseError("invalid_request_error", LlmErrorCode.INVALID_REQUEST)
    @Test fun sseErrorAuth() = assertSseError("authentication_error", LlmErrorCode.AUTH)
    @Test fun sseErrorNotFound() = assertSseError("not_found_error", LlmErrorCode.MODEL_NOT_FOUND)

    // ──  malformed / 截断 ───────────────────────────────────────────────────

    @Test
    fun malformedJsonMidStream() = runTest {
        server.enqueue(sseResponse("data: {broken\n\n"))
        val chunks = adapter.stream(request()).toList()
        assertTrue(chunks.any { it is StreamChunk.Error })
        assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
    }

    @Test
    fun truncatedStreamIsErrorNotStop() = runTest {
        // 有正文但无 message_stop 即 EOF → 不能谎报 STOP
        server.enqueue(
            sseResponse(
                sse(
                    """{"type":"message_start","message":{"usage":{"input_tokens":3}}}""",
                    """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"半"}}""",
                )
            )
        )
        val chunks = adapter.stream(request()).toList()
        val err = chunks.filterIsInstance<StreamChunk.Error>().single()
        assertEquals(LlmErrorCode.INFERENCE, err.failure.code)
        assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
        // 截断也要把已开的块收尾（防御性 BlockEnd）
        assertTrue(chunks.any { it is StreamChunk.BlockEnd && it.block == ContentBlock.Text("半") })
    }

    // ── 非流式兜底 ──────────────────────────────────────────────────────────

    @Test
    fun nonStreamJsonFallback() = runTest {
        server.enqueue(
            MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"id":"msg_1","role":"assistant","content":[{"type":"text","text":"你好"}],"model":"claude-test","stop_reason":"end_turn","usage":{"input_tokens":5,"output_tokens":2}}""")
        )
        val chunks = adapter.stream(request()).toList()
        assertTrue(chunks.contains(StreamChunk.TextDelta(0, "你好")))
        assertTrue(chunks.contains(StreamChunk.BlockEnd(0, ContentBlock.Text("你好"))))
        assertEquals(StreamChunk.Finish(FinishReason.STOP), chunks.last())
    }

    // ── 取消与单飞 ──────────────────────────────────────────────────────────

    @Test
    fun stopMidStreamYieldsCancelled() = runBlocking {
        val longBody = sse(
            """{"type":"message_start","message":{"usage":{"input_tokens":3}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"a"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"b"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"c"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}""",
            """{"type":"message_stop"}""",
        )
        server.enqueue(sseResponse(longBody).throttleBody(8, 60, TimeUnit.MILLISECONDS))
        val collected = ArrayList<StreamChunk>()
        val job = async { adapter.stream(request()).toList(collected) }
        withTimeout(10_000) { while (collected.isEmpty()) delay(10) }
        adapter.stop()
        withTimeout(10_000) { job.await() }
        assertEquals(StreamChunk.Finish(FinishReason.CANCELLED), collected.last())
    }

    @Test
    fun singleFlightRejectsSecondStream() {
        runBlocking {
            server.enqueue(sseResponse(textEvents()).setBodyDelay(400, TimeUnit.MILLISECONDS))
            val first = async { adapter.stream(request()).toList() }
            delay(150)
            val second = adapter.stream(request()).toList()
            val err = second.filterIsInstance<StreamChunk.Error>().single()
            assertEquals(LlmErrorCode.INVALID_REQUEST, err.failure.code)
            first.await()
        }
    }

    // ── 请求装配：思考双形态 + 温度剥离 + max_tokens 联动 ───────────────────

    @Test
    fun wireRequestAdaptiveShape() = runTest {
        server.enqueue(sseResponse(textEvents()))
        adapter.stream(request(thinking = ThinkingLevel.MEDIUM)).toList()
        val recorded = server.takeRequest()
        assertEquals("/v1/messages", recorded.path)
        assertEquals(key, recorded.getHeader("x-api-key"))
        assertEquals("2023-06-01", recorded.getHeader("anthropic-version"))
        assertEquals("text/event-stream", recorded.getHeader("Accept"))
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals(true, body["stream"]!!.jsonPrimitive.boolean)
        assertEquals("adaptive", body["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("medium", body["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals(64, body["max_tokens"]!!.jsonPrimitive.content.toInt())
        // 思考开启 → 剥离温度三件套
        assertNull(body["temperature"])
        assertNull(body["top_p"])
        assertNull(body["top_k"])
        val messages = body["messages"]!!.jsonArray
        assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("hi", messages[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertNull(body["system"])
    }

    @Test
    fun wireRequestBudgetShapeRaisesMaxTokens() = runTest {
        server.enqueue(sseResponse(textEvents()))
        budgetAdapter().stream(request(thinking = ThinkingLevel.MEDIUM, maxTokens = 64)).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("enabled", body["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(8192, body["thinking"]!!.jsonObject["budget_tokens"]!!.jsonPrimitive.content.toInt())
        // budget 8192 → max_tokens 抬到 9216（budget + 1024）
        assertEquals(9216, body["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertNull(body["output_config"])
        assertNull(body["temperature"])
    }

    @Test
    fun wireRequestBudgetOffOmitsThinkingKeepsTemperature() = runTest {
        server.enqueue(sseResponse(textEvents()))
        budgetAdapter().stream(request(thinking = ThinkingLevel.OFF)).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertNull(body["thinking"])
        assertNull(body["output_config"])
        assertEquals(64, body["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals(0.7f, body["temperature"]!!.jsonPrimitive.content.toFloat())
    }

    @Test
    fun wireRequestAdaptiveOffSendsDisabled() = runTest {
        server.enqueue(sseResponse(textEvents()))
        adapter.stream(request(thinking = ThinkingLevel.OFF)).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("disabled", body["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertNull(body["output_config"])
        // off → thinkingOn=false → 保留温度
        assertEquals(0.7f, body["temperature"]!!.jsonPrimitive.content.toFloat())
    }

    @Test
    fun systemTopLevelAndMerged() = runTest {
        server.enqueue(sseResponse(textEvents()))
        adapter.stream(
            request(
                messages = listOf(
                    ChatMessage(Role.SYSTEM, "你是助手"),
                    ChatMessage(Role.SYSTEM, "简洁"),
                    ChatMessage(Role.USER, "hi"),
                )
            )
        ).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("你是助手\n\n简洁", body["system"]!!.jsonPrimitive.content)
        val messages = body["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
    }

    @Test
    fun toolResultBecomesUserBlock() = runTest {
        server.enqueue(sseResponse(textEvents()))
        adapter.stream(
            request(
                messages = listOf(
                    ChatMessage(Role.USER, "天气?"),
                    ChatMessage(
                        Role.ASSISTANT,
                        "我来查",
                        toolCalls = listOf(ToolCallRef("toolu_1", "get_weather", "{}")),
                    ),
                    ChatMessage(Role.TOOL, "晴", toolCallId = "toolu_1"),
                )
            )
        ).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val messages = body["messages"]!!.jsonArray
        assertEquals(3, messages.size)
        val toolMsg = messages[2].jsonObject
        assertEquals("user", toolMsg["role"]!!.jsonPrimitive.content)
        val content = toolMsg["content"]!!.jsonArray
        assertEquals("tool_result", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("toolu_1", content[0].jsonObject["tool_use_id"]!!.jsonPrimitive.content)
        assertEquals("晴", content[0].jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun multipleToolResultsMergedIntoOneUserMessage() = runTest {
        server.enqueue(sseResponse(textEvents()))
        adapter.stream(
            request(
                messages = listOf(
                    ChatMessage(Role.USER, "查两件事"),
                    ChatMessage(
                        Role.ASSISTANT,
                        "",
                        toolCalls = listOf(
                            ToolCallRef("toolu_a", "get_weather", "{}"),
                            ToolCallRef("toolu_b", "get_time", "{}"),
                        ),
                    ),
                    ChatMessage(Role.TOOL, "晴", toolCallId = "toolu_a"),
                    ChatMessage(Role.TOOL, "12:00", toolCallId = "toolu_b"),
                )
            )
        ).toList()
        val messages = Json.parseToJsonElement(server.takeRequest().body.readUtf8())
            .jsonObject["messages"]!!.jsonArray
        assertEquals(3, messages.size)
        val content = messages[2].jsonObject["content"]!!.jsonArray
        assertEquals(2, content.size)
        assertEquals(
            listOf("toolu_a", "toolu_b"),
            content.map { it.jsonObject["tool_use_id"]!!.jsonPrimitive.content },
        )
    }

    @Test
    fun danglingToolUseGetsSyntheticErrorResult() = runTest {
        server.enqueue(sseResponse(textEvents()))
        adapter.stream(
            request(
                messages = listOf(
                    ChatMessage(Role.USER, "查"),
                    ChatMessage(
                        Role.ASSISTANT,
                        "",
                        toolCalls = listOf(ToolCallRef("toolu_lost", "get_weather", "{}")),
                    ),
                    ChatMessage(Role.USER, "继续"),
                )
            )
        ).toList()
        val messages = Json.parseToJsonElement(server.takeRequest().body.readUtf8())
            .jsonObject["messages"]!!.jsonArray
        val toolResult = messages[2].jsonObject["content"]!!.jsonArray[0].jsonObject
        assertEquals("toolu_lost", toolResult["tool_use_id"]!!.jsonPrimitive.content)
        assertTrue(toolResult["is_error"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun orphanToolResultBecomesPlainUserText() = runTest {
        server.enqueue(sseResponse(textEvents()))
        adapter.stream(
            request(
                messages = listOf(
                    ChatMessage(Role.USER, "你好"),
                    ChatMessage(Role.TOOL, "孤立结果", toolCallId = "toolu_x"),
                )
            )
        ).toList()
        val messages = Json.parseToJsonElement(server.takeRequest().body.readUtf8())
            .jsonObject["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        assertEquals("user", messages[1].jsonObject["role"]!!.jsonPrimitive.content)
        assertTrue(
            messages[1].jsonObject["content"]!!.jsonPrimitive.content.contains("孤立结果"),
        )
    }

    @Test
    fun stopSequencesForwarded() = runTest {
        server.enqueue(sseResponse(textEvents()))
        adapter.stream(
            GenerateRequest(
                model = "claude-test",
                messages = listOf(ChatMessage(Role.USER, "hi")),
                sampling = SamplingParams(maxTokens = 64, stopSequences = listOf("STOP", "END")),
                thinkingLevel = ThinkingLevel.OFF,
            )
        ).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val seqs = body["stop_sequences"]!!.jsonArray
        assertEquals(listOf("STOP", "END"), seqs.map { it.jsonPrimitive.content })
    }

    // ── 认证模式与密钥纪律 ──────────────────────────────────────────────────

    @Test
    fun bearerAuthMode() = runTest {
        val bearer = AnthropicAdapter(
            AnthropicConfig(
                baseUrl = server.url("/v1").toString(),
                apiKeyProvider = { key },
                authMode = AnthropicAuthMode.BEARER,
            )
        )
        server.enqueue(MockResponse().setBody("""{"data":[]}"""))
        bearer.listModels()
        val recorded = server.takeRequest()
        assertEquals("Bearer $key", recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("x-api-key"))
    }

    @Test
    fun extraHeadersApplied() = runTest {
        val withExtra = AnthropicAdapter(
            AnthropicConfig(
                baseUrl = server.url("/v1").toString(),
                apiKeyProvider = { key },
                extraHeaders = mapOf("X-Custom" to "abc"),
            )
        )
        server.enqueue(MockResponse().setBody("""{"data":[]}"""))
        withExtra.listModels()
        assertEquals("abc", server.takeRequest().getHeader("X-Custom"))
    }

    @Test
    fun invalidImageFileRejectedLocally() = runTest {
        val chunks = adapter.stream(request(images = listOf("/nonexistent/x.png"))).toList()
        val err = chunks.filterIsInstance<StreamChunk.Error>().single()
        assertEquals(LlmErrorCode.INVALID_REQUEST, err.failure.code)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun imageAssembledAsBase64Block() = runTest {
        server.enqueue(sseResponse(textEvents()))
        adapter.stream(request(images = listOf(tempRedPng()))).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val content = body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("image", content[1].jsonObject["type"]!!.jsonPrimitive.content)
        val source = content[1].jsonObject["source"]!!.jsonObject
        assertEquals("base64", source["type"]!!.jsonPrimitive.content)
        assertEquals("image/png", source["media_type"]!!.jsonPrimitive.content)
        val data = source["data"]!!.jsonPrimitive.content
        assertTrue(data.isNotEmpty())
        assertFalse(data.startsWith("data:"), "Anthropic source.data 应为裸 base64（非 data URL）")
    }

    @Test
    fun textOnlyContentRemainsString() = runTest {
        server.enqueue(sseResponse(textEvents()))
        adapter.stream(request()).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val content = body["messages"]!!.jsonArray[0].jsonObject["content"]!!
        assertEquals("hi", content.jsonPrimitive.content, "纯文本 content 仍为字符串（非数组）")
    }

    /** 生成临时纯红 PNG（javax.imageio，JVM 测试用），返回绝对路径。 */
    private fun tempRedPng(): String {
        val img = java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 8) for (y in 0 until 8) img.setRGB(x, y, 0xFF0000)
        val f = java.io.File.createTempFile("aih-vision", ".png")
        javax.imageio.ImageIO.write(img, "png", f)
        f.deleteOnExit()
        return f.absolutePath
    }

    @Test
    fun keyRedactedFromErrorEcho() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"type":"error","error":{"type":"authentication_error","message":"invalid key $key provided"}}""")
        )
        val chunks = adapter.stream(request()).toList()
        val err = chunks.filterIsInstance<StreamChunk.Error>().single()
        assertFalse(err.failure.message.contains(key))
        assertTrue(err.failure.message.contains("***"))
    }

    @Test
    fun configToStringNeverLeaksKey() {
        val config = AnthropicConfig(baseUrl = "https://api.anthropic.com/v1", apiKeyProvider = { key })
        assertFalse(config.toString().contains(key))
        assertFalse(adapter.id.contains(key))
    }
}