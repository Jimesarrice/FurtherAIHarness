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
 * 适配器行为矩阵（MockWebServer，离线可复跑）。
 * 真实 Ollama 端到端另见 [OllamaEndToEndTest]。
 */
class OpenAiAdapterMockTest {

    private lateinit var server: MockWebServer
    private lateinit var adapter: OpenAiCompatAdapter

    private val key = "sk-test-SECRET-123"

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
        adapter = OpenAiCompatAdapter(
            OpenAiCompatConfig(
                baseUrl = server.url("/v1").toString(),
                apiKeyProvider = { key },
                thinkingProfile = ThinkingProfile.OPENAI_STANDARD,
                chatCompletionsOnly = true,
            )
        )
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private fun request(
        thinking: ThinkingLevel = ThinkingLevel.MEDIUM,
        images: List<String> = emptyList(),
    ) = GenerateRequest(
        model = "test-model",
        messages = listOf(ChatMessage(Role.USER, "hi")),
        sampling = SamplingParams(maxTokens = 64),
        thinkingLevel = thinking,
        imagePaths = images,
    )

    private fun sse(vararg payloads: String): String =
        payloads.joinToString("") { "data: $it\n\n" }

    private fun chunk(delta: String, finish: String? = null): String {
        val fr = if (finish == null) "null" else "\"$finish\""
        return """{"id":"c1","choices":[{"index":0,"delta":$delta,"finish_reason":$fr}]}"""
    }

    private fun sseResponse(body: String): MockResponse =
        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)

    // ── 模型发现 ────────────────────────────────────────────────────────────

    @Test
    fun listModelsParsesAndSendsAuth() = runTest {
        server.enqueue(
            MockResponse().setBody("""{"data":[{"id":"m1","owned_by":"library"},{"id":"m2"}]}""")
        )
        val models = adapter.listModels()
        assertEquals(listOf(RemoteModel("m1", "library"), RemoteModel("m2", null)), models)
        val recorded = server.takeRequest()
        assertEquals("/v1/models", recorded.path)
        assertEquals("Bearer $key", recorded.getHeader("Authorization"))
    }

    @Test
    fun listModels401MapsAuth() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad key"}}"""))
        val ex = runCatching { adapter.listModels() }.exceptionOrNull()
        assertIs<OpenAiCompatException>(ex)
        assertEquals(LlmErrorCode.AUTH, ex.failure.code)
        assertEquals(401, ex.failure.rawStatus)
    }

    @Test
    fun listModelsNetworkFailure() = runTest {
        val url = server.url("/v1").toString()
        server.shutdown()
        val dead = OpenAiCompatAdapter(OpenAiCompatConfig(baseUrl = url))
        val ex = runCatching { dead.listModels() }.exceptionOrNull()
        assertIs<OpenAiCompatException>(ex)
        assertEquals(LlmErrorCode.NETWORK, ex.failure.code)
        assertTrue(ex.failure.retryable)
    }

    // ── 流式：正文 ──────────────────────────────────────────────────────────

    @Test
    fun textStreamBlockLifecycle() = runTest {
        server.enqueue(
            sseResponse(
                sse(
                    chunk("""{"role":"assistant","content":"你"}"""),
                    chunk("""{"content":"好"}"""),
                    chunk("{}", finish = "stop"),
                    """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12}}""",
                    "[DONE]",
                )
            )
        )
        val chunks = adapter.stream(request()).toList()
        assertEquals(
            listOf(
                StreamChunk.BlockStart(0, BlockType.TEXT),
                StreamChunk.TextDelta(0, "你"),
                StreamChunk.TextDelta(0, "好"),
                StreamChunk.BlockEnd(0, ContentBlock.Text("你好")),
                StreamChunk.Usage(dev.aiharness.core.engine.TokenUsage(inputTokens = 10, outputTokens = 2)),
                StreamChunk.Finish(FinishReason.STOP),
            ),
            chunks,
        )
    }

    @Test
    fun finishLengthMapsLength() = runTest {
        server.enqueue(sseResponse(sse(chunk("""{"content":"x"}"""), chunk("{}", finish = "length"), "[DONE]")))
        val chunks = adapter.stream(request()).toList()
        assertEquals(StreamChunk.Finish(FinishReason.LENGTH), chunks.last())
    }

    // ── 流式：思考（Ollama reasoning 与 DeepSeek reasoning_content 双形态）────

    @Test
    fun ollamaReasoningThenTextOrdering() = runTest {
        server.enqueue(
            sseResponse(
                sse(
                    chunk("""{"content":"","reasoning":"Think"}"""),
                    chunk("""{"content":"","reasoning":"ing"}"""),
                    chunk("""{"content":"答","reasoning":""}"""),
                    chunk("""{"content":"案"}"""),
                    chunk("{}", finish = "stop"),
                    "[DONE]",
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
                StreamChunk.Finish(FinishReason.STOP),
            ),
            chunks,
        )
    }

    @Test
    fun reasoningContentVariantAccepted() = runTest {
        server.enqueue(
            sseResponse(
                sse(
                    chunk("""{"reasoning_content":"思"}"""),
                    chunk("""{"content":"答"}"""),
                    chunk("{}", finish = "stop"),
                    "[DONE]",
                )
            )
        )
        val chunks = adapter.stream(request()).toList()
        assertTrue(chunks.contains(StreamChunk.ReasoningDelta(0, "思")))
        assertTrue(chunks.contains(StreamChunk.TextDelta(1, "答")))
    }

    // ── 流式：工具调用 ──────────────────────────────────────────────────────

    @Test
    fun toolCallDeltasAggregated() = runTest {
        server.enqueue(
            sseResponse(
                sse(
                    chunk("""{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"get_weather","arguments":"{\"city\":"}}]}"""),
                    chunk("""{"tool_calls":[{"index":0,"function":{"arguments":"\"北京\"}"}}]}"""),
                    chunk("{}", finish = "tool_calls"),
                    "[DONE]",
                )
            )
        )
        val chunks = adapter.stream(request()).toList()
        assertEquals(
            listOf(
                StreamChunk.BlockStart(0, BlockType.TOOL_CALL),
                StreamChunk.ToolCallDelta(0, "call_1", "get_weather", "{\"city\":"),
                StreamChunk.ToolCallDelta(0, "call_1", null, "\"北京\"}"),
                StreamChunk.BlockEnd(0, ContentBlock.ToolCall("call_1", "get_weather", "{\"city\":\"北京\"}")),
                StreamChunk.Finish(FinishReason.TOOL_CALLS),
            ),
            chunks,
        )
    }

    // ── 用量归一 ────────────────────────────────────────────────────────────

    @Test
    fun usageSplitsCachedAndReasoning() = runTest {
        server.enqueue(
            sseResponse(
                sse(
                    chunk("""{"content":"x"}"""),
                    chunk("{}", finish = "stop"),
                    """{"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":50,"total_tokens":150,"prompt_tokens_details":{"cached_tokens":20},"completion_tokens_details":{"reasoning_tokens":30}}}""",
                    "[DONE]",
                )
            )
        )
        val chunks = adapter.stream(request()).toList()
        val usage = chunks.filterIsInstance<StreamChunk.Usage>().single()
        assertEquals(80, usage.usage.inputTokens)
        assertEquals(20, usage.usage.outputTokens)
        assertEquals(30, usage.usage.reasoningTokens)
        assertEquals(20, usage.usage.cacheReadTokens)
        assertEquals(0, usage.usage.cacheWriteTokens)
    }

    // ── 错误归一化 ──────────────────────────────────────────────────────────

    private fun assertHttpError(code: Int, expected: LlmErrorCode) {
        runTest {
            server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":{"message":"e$code"}}"""))
            val chunks = adapter.stream(request()).toList()
            val err = chunks.filterIsInstance<StreamChunk.Error>().single()
            assertEquals(expected, err.failure.code)
            assertEquals(code, err.failure.rawStatus)
            assertFalse(err.failure.retryable)
            assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
        }
    }

    @Test fun http401() = assertHttpError(401, LlmErrorCode.AUTH)
    @Test fun http403() = assertHttpError(403, LlmErrorCode.AUTH)
    @Test fun http404() = assertHttpError(404, LlmErrorCode.MODEL_NOT_FOUND)
    @Test fun http429() = assertHttpError(429, LlmErrorCode.RATE_LIMIT)
    @Test fun http400() = assertHttpError(400, LlmErrorCode.INVALID_REQUEST)
    @Test fun http500() = assertHttpError(500, LlmErrorCode.SERVER)

    @Test
    fun malformedJsonMidStream() = runTest {
        server.enqueue(sseResponse("data: {broken\n\n"))
        val chunks = adapter.stream(request()).toList()
        assertTrue(chunks.any { it is StreamChunk.Error })
        assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
    }

    @Test
    fun truncatedStreamIsErrorNotStop() = runTest {
        server.enqueue(sseResponse(sse(chunk("""{"content":"半"}"""))))
        val chunks = adapter.stream(request()).toList()
        val err = chunks.filterIsInstance<StreamChunk.Error>().single()
        assertEquals(LlmErrorCode.INFERENCE, err.failure.code)
        assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
    }

    // ── 非流式兜底 ──────────────────────────────────────────────────────────

    @Test
    fun nonStreamJsonFallback() = runTest {
        server.enqueue(
            MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"index":0,"message":{"role":"assistant","content":"你好"},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}""")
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
            chunk("""{"content":"a"}"""),
            chunk("""{"content":"b"}"""),
            chunk("""{"content":"c"}"""),
            chunk("{}", finish = "stop"),
            "[DONE]",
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
            server.enqueue(
                sseResponse(sse(chunk("""{"content":"a"}"""), chunk("{}", finish = "stop"), "[DONE]"))
                    .setBodyDelay(400, TimeUnit.MILLISECONDS)
            )
            val first = async { adapter.stream(request()).toList() }
            delay(150)
            val second = adapter.stream(request()).toList()
            val err = second.filterIsInstance<StreamChunk.Error>().single()
            assertEquals(LlmErrorCode.INVALID_REQUEST, err.failure.code)
            first.await()
        }
    }

    // ── 请求装配与密钥纪律 ──────────────────────────────────────────────────

    @Test
    fun uncappedOutputOmitsMaxTokens() = runTest {
        server.enqueue(sseResponse(sse(chunk("""{"content":"x"}"""), chunk("{}", finish = "stop"), "[DONE]")))
        adapter.stream(request().copy(sampling = SamplingParams())).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertNull(body["max_tokens"])
    }

    @Test
    fun wireRequestShapeAndEffort() = runTest {
        server.enqueue(sseResponse(sse(chunk("""{"content":"x"}"""), chunk("{}", finish = "stop"), "[DONE]")))
        adapter.stream(request(thinking = ThinkingLevel.MEDIUM)).toList()
        val recorded = server.takeRequest()
        assertEquals("Bearer $key", recorded.getHeader("Authorization"))
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals(true, body["stream"]!!.jsonPrimitive.boolean)
        assertEquals("medium", body["reasoning_effort"]!!.jsonPrimitive.content)
        assertEquals(64, body["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals(true, body["stream_options"]!!.jsonObject["include_usage"]!!.jsonPrimitive.boolean)
        val messages = body["messages"]!!.jsonArray
        assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("hi", messages[0].jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun stripProfileOmitsEffort() = runTest {
        val stripAdapter = OpenAiCompatAdapter(
            OpenAiCompatConfig(baseUrl = server.url("/v1").toString(), thinkingProfile = ThinkingProfile.STRIP, chatCompletionsOnly = true)
        )
        server.enqueue(sseResponse(sse(chunk("""{"content":"x"}"""), chunk("{}", finish = "stop"), "[DONE]")))
        stripAdapter.stream(request()).toList()
        val recorded = server.takeRequest()
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertNull(body["reasoning_effort"])
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test
    fun invalidImageFileRejectedLocally() = runTest {
        val chunks = adapter.stream(request(images = listOf("/nonexistent/x.png"))).toList()
        val err = chunks.filterIsInstance<StreamChunk.Error>().single()
        assertEquals(LlmErrorCode.INVALID_REQUEST, err.failure.code)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun imageAssembledAsContentParts() = runTest {
        server.enqueue(sseResponse(sse(chunk("""{"content":"ok"}"""), chunk("{}", finish = "stop"), "[DONE]")))
        adapter.stream(request(images = listOf(tempRedPng()))).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val content = body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("hi", content[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("image_url", content[1].jsonObject["type"]!!.jsonPrimitive.content)
        val url = content[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content
        assertTrue(url.startsWith("data:image/png;base64,"), "应为 PNG data URL：${url.take(40)}")
        assertEquals("auto", content[1].jsonObject["image_url"]!!.jsonObject["detail"]!!.jsonPrimitive.content)
    }

    @Test
    fun textOnlyContentRemainsString() = runTest {
        server.enqueue(sseResponse(sse(chunk("""{"content":"ok"}"""), chunk("{}", finish = "stop"), "[DONE]")))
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
                .setBody("""{"error":{"message":"invalid key $key provided"}}""")
        )
        val chunks = adapter.stream(request()).toList()
        val err = chunks.filterIsInstance<StreamChunk.Error>().single()
        assertFalse(err.failure.message.contains(key))
        assertTrue(err.failure.message.contains("***"))
    }

    @Test
    fun configToStringNeverLeaksKey() {
        val config = OpenAiCompatConfig(baseUrl = "https://x/v1", apiKeyProvider = { key })
        assertFalse(config.toString().contains(key))
        assertFalse(adapter.id.contains(key))
    }
}