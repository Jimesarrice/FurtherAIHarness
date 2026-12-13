package dev.aiharness.engine.cloud

import dev.aiharness.agent.AgentEvent
import dev.aiharness.agent.AgentLoop
import dev.aiharness.agent.CalculateTool
import dev.aiharness.agent.ToolRegistry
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
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.MessageProjection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenAiResponsesTest {
    private val request = GenerateRequest(
        model = "kimi-k3-custom", // A vendor-like model name alone cannot bypass Responses.
        messages = listOf(ChatMessage(Role.USER, "hello")),
        sampling = SamplingParams(maxTokens = 128),
        thinkingLevel = ThinkingLevel.HIGH,
    )

    private fun MockWebServer.adapter(readTimeoutMs: Long = 2_000) = OpenAiCompatAdapter(OpenAiCompatConfig(
        baseUrl = "http://127.0.0.1:$port/v1",
        readTimeoutMs = readTimeoutMs,
        apiKeyProvider = { "lan-test-key" },
    ))

    private fun sse(vararg payloads: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody(payloads.joinToString("") { "data: $it\n\n" })

    private fun chatReply() = sse(
        """{"choices":[{"index":0,"delta":{"content":"chat fallback"},"finish_reason":"stop"}]}""",
        "[DONE]",
    )

    private val unsupportedError = """{"type":"error","code":"unsupported_endpoint","message":"Responses API is not supported"}"""

    @Test
    fun responsesUsesStatelessHistoryAndPreservesReasoningToolsAndUsage() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(
                """{"type":"response.created","response":{"id":"r"}}""",
                """{"type":"response.reasoning_summary_text.delta","output_index":0,"summary_index":0,"delta":"think"}""",
                """{"type":"response.output_text.delta","output_index":1,"content_index":0,"delta":"hi"}""",
                """{"type":"response.output_text.done","output_index":1,"content_index":0,"text":"hi"}""",
                """{"type":"response.output_item.added","output_index":2,"item":{"type":"function_call","id":"fc_2","call_id":"call_new","name":"calculate","arguments":""}}""",
                """{"type":"response.function_call_arguments.delta","output_index":2,"delta":"{\"x\":"}""",
                """{"type":"response.function_call_arguments.delta","output_index":2,"delta":"2}"}""",
                """{"type":"response.function_call_arguments.done","output_index":2,"arguments":"{\"x\":2}"}""",
                """{"type":"response.completed","response":{"output":[{"type":"reasoning","summary":[{"type":"summary_text","text":"think"}]},{"type":"message","content":[{"type":"output_text","text":"hi"}]},{"type":"function_call","id":"fc_2","call_id":"call_new","name":"calculate","arguments":"{\"x\":2}"}],"usage":{"input_tokens":20,"output_tokens":10,"input_tokens_details":{"cached_tokens":3},"output_tokens_details":{"reasoning_tokens":4}}}}""",
            ))
            val response = server.adapter().stream(request.copy(
                messages = listOf(ChatMessage(Role.SYSTEM, "system"), ChatMessage(Role.USER, "first"),
                    ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCallRef("call_old", "calculate", "{}"))),
                    ChatMessage(Role.TOOL, "result", toolCallId = "call_old"), ChatMessage(Role.USER, "last")),
                tools = listOf(ToolSchema("calculate", "do math", """{"type":"object"}""")),
            )).toList()
            val sent = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("/v1/responses", sent.path)
            assertEquals("127.0.0.1:${server.port}", sent.getHeader("Host"))
            assertEquals("Bearer lan-test-key", sent.getHeader("Authorization"))
            val body = Json.parseToJsonElement(sent.body.readUtf8()).jsonObject
            assertFalse(body.getValue("store").jsonPrimitive.boolean)
            assertNull(body["previous_response_id"])
            assertEquals("128", body.getValue("max_output_tokens").jsonPrimitive.content)
            assertEquals("high", body.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
            val input = body.getValue("input").jsonArray.map { it.jsonObject }
            assertEquals(listOf("message", "message", "function_call", "function_call_output", "message"), input.map { it.getValue("type").jsonPrimitive.content })
            assertEquals(listOf("system", "user", "user"), input.mapNotNull { it["role"]?.jsonPrimitive?.content })
            assertEquals("call_old", input[3].getValue("call_id").jsonPrimitive.content)
            assertEquals("result", input[3].getValue("output").jsonPrimitive.content)
            assertEquals("calculate", body.getValue("tools").jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content)
            assertEquals(listOf("hi"), response.filterIsInstance<StreamChunk.TextDelta>().map { it.text })
            assertEquals(listOf("think"), response.filterIsInstance<StreamChunk.ReasoningDelta>().map { it.text })
            assertEquals(ContentBlock.ToolCall("call_new", "calculate", """{"x":2}"""), response.filterIsInstance<StreamChunk.BlockEnd>().last().block)
            assertEquals(TokenUsage(17, 6, 4, 3, cacheMetricsAvailable = true), response.filterIsInstance<StreamChunk.Usage>().single().usage)
            assertEquals(StreamChunk.Finish(FinishReason.TOOL_CALLS), response.last())
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun typedHistorySurvivesThreeTurnsToolResultAndReopening() = runBlocking {
        val posts = mutableListOf<List<String>>()
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val sent = chain.request()
            assertEquals("POST", sent.method)
            assertEquals("/v1/responses", sent.url.encodedPath)
            val body = Json.parseToJsonElement(okio.Buffer().also { sent.body!!.writeTo(it) }.readUtf8()).jsonObject
            val input = body.getValue("input").jsonArray.map { it.jsonObject }
            val types = input.map { it["type"]?.jsonPrimitive?.content.orEmpty() }
            posts.add(input.map { it["role"]?.jsonPrimitive?.content ?: it.getValue("type").jsonPrimitive.content })
            // Model a gateway that accepts a one-turn request, but requires type tags for history replay.
            val rejectsHistory = posts.size > 1 && types.any { it.isEmpty() }
            val output = if (posts.size == 2) {
                """[{"type":"function_call","call_id":"call_math","name":"calculate","arguments":"{\"expression\":\"2+3\"}"}]"""
            } else {
                """[{"type":"message","content":[{"type":"output_text","text":"reply ${posts.size}"}]}]"""
            }
            if (posts.size in 3..5 && !rejectsHistory) {
                val call = input.single { it["type"]?.jsonPrimitive?.content == "function_call" }
                val result = input.single { it["type"]?.jsonPrimitive?.content == "function_call_output" }
                assertEquals("call_math", call.getValue("call_id").jsonPrimitive.content)
                assertEquals(call["call_id"], result["call_id"])
                assertEquals("5", result.getValue("output").jsonPrimitive.content)
            }
            Response.Builder().request(sent).protocol(Protocol.HTTP_1_1)
                .code(if (rejectsHistory) 400 else 200).message(if (rejectsHistory) "Bad Request" else "OK")
                .body(if (rejectsHistory) {
                    """{"error":{"message":"Cannot determine type of 'item'"}}""".toResponseBody()
                } else {
                    "data: {\"type\":\"response.completed\",\"response\":{\"output\":$output}}\n\n"
                        .toResponseBody("text/event-stream".toMediaType())
                }).build()
        }.build()
        val store = InMemoryEventStore()
        val sessionId = "synthetic"
        fun open() = AgentLoop(
            OpenAiCompatAdapter(OpenAiCompatConfig(baseUrl = "https://synthetic.invalid/v1"), transport),
            ToolRegistry(listOf(CalculateTool.definition)), eventStore = store, sessionId = sessionId,
        )
        suspend fun turn(loop: AgentLoop, number: Int): List<AgentEvent> {
            val system = ChatMessage(Role.SYSTEM, "synthetic system")
            val history = MessageProjection.deriveMessages(store.events(sessionId))
            val events = loop.run(request.copy(messages = listOf(system) + history + ChatMessage(Role.USER, "turn $number"))).toList()
            assertEquals(emptyList(), events.filterIsInstance<AgentEvent.ModelChunk>().map { it.chunk }.filterIsInstance<StreamChunk.Error>())
            assertEquals(FinishReason.STOP, events.filterIsInstance<AgentEvent.Completed>().single().finishReason)
            return events
        }
        val active = open()
        turn(active, 1)
        assertEquals("5", turn(active, 2).filterIsInstance<AgentEvent.ToolExecuted>().single().result.content)
        turn(active, 3)
        turn(open(), 4)
        assertEquals(listOf(
            listOf("system", "user"),
            listOf("system", "user", "assistant", "user"),
            listOf("system", "user", "assistant", "user", "function_call", "function_call_output"),
            listOf("system", "user", "assistant", "user", "function_call", "function_call_output", "assistant", "user"),
            listOf("system", "user", "assistant", "user", "function_call", "function_call_output", "assistant", "user", "assistant", "user"),
        ), posts)
    }

    @Test fun encryptedReasoningIsReplayedWithItsFunctionCallOnTheSameAdapter() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(
                """{"type":"response.completed","response":{"output":[{"type":"reasoning","id":"rs_1","summary":[],"encrypted_content":"opaque"},{"type":"function_call","id":"fc_1","call_id":"call_1","name":"calculate","arguments":"{}"}]}}""",
            ))
            server.enqueue(sse("""{"type":"response.completed","response":{"output":[]}}"""))
            val adapter = OpenAiCompatAdapter(OpenAiCompatConfig(server.url("/v1").toString(), responsesOnly = true))
            val initial = request.copy(sessionId = "replay-test")
            val call = adapter.stream(initial).toList().filterIsInstance<StreamChunk.BlockEnd>()
                .map { it.block }.filterIsInstance<ContentBlock.ToolCall>().single()
            adapter.stream(initial.copy(messages = initial.messages + listOf(
                ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCallRef(call.id, call.name, call.argumentsJson))),
                ChatMessage(Role.TOOL, "result", toolCallId = call.id),
            ))).toList()
            assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            val followUp = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            val input = Json.parseToJsonElement(followUp.body.readUtf8()).jsonObject.getValue("input").jsonArray
                .map { it.jsonObject }
            assertEquals(listOf("message", "reasoning", "function_call", "function_call_output"), input.map { it.getValue("type").jsonPrimitive.content })
            assertEquals("opaque", input[1].getValue("encrypted_content").jsonPrimitive.content)
            assertEquals("call_1", input[2].getValue("call_id").jsonPrimitive.content)
            assertEquals(input[2]["call_id"], input[3]["call_id"])
        }
    }

    @Test fun clearEndpointRejectionFallsBackOnceWithOriginalChatPayload() = runBlocking {
        val rejections = listOf(
            MockResponse().setResponseCode(404).setBody("404 page not found"),
            MockResponse().setResponseCode(404).setBody("Cannot POST /v1/responses"),
            MockResponse().setResponseCode(400).setBody("""{"error":{"code":"unsupported_endpoint"}}"""),
            MockResponse().setResponseCode(422).setBody("""{"detail":"Responses API is not supported"}"""),
            MockResponse().setResponseCode(405),
            MockResponse().setResponseCode(501),
            sse(unsupportedError),
        )
        for (rejection in rejections) MockWebServer().use { server ->
            server.enqueue(rejection)
            server.enqueue(chatReply())
            val response = server.adapter().stream(request.copy(sampling = request.sampling.copy(seed = 123))).toList()
            assertEquals(StreamChunk.Finish(FinishReason.STOP), response.last())
            assertEquals("chat fallback", response.filterIsInstance<StreamChunk.TextDelta>().single().text)
            assertEquals("/v1/responses", assertNotNull(server.takeRequest(1, TimeUnit.SECONDS)).path)
            val fallback = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("/v1/chat/completions", fallback.path)
            assertEquals("127.0.0.1:${server.port}", fallback.getHeader("Host"))
            assertEquals("Bearer lan-test-key", fallback.getHeader("Authorization"))
            val body = Json.parseToJsonElement(fallback.body.readUtf8()).jsonObject
            assertNotNull(body["messages"])
            assertEquals("high", body.getValue("reasoning_effort").jsonPrimitive.content)
            assertEquals("123", body.getValue("seed").jsonPrimitive.content)
            assertTrue(body.getValue("stream_options").jsonObject.getValue("include_usage").jsonPrimitive.boolean)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun noReplayOnOperationalErrorsTimeoutOrAcceptedStream() = runBlocking {
        val failures = listOf(
            MockResponse().setResponseCode(401), MockResponse().setResponseCode(403),
            MockResponse().setResponseCode(429).setHeader("Retry-After", "0"),
            MockResponse().setResponseCode(503).setHeader("Retry-After", "0"), MockResponse().setResponseCode(500),
            MockResponse().setResponseCode(404).setBody("""{"error":{"code":"model_not_found"}}"""),
            MockResponse().setResponseCode(400).setBody("""{"error":{"message":"temperature out of range"}}"""),
            MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE),
            MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Cannot determine type of 'item'"}}"""),
            sse("""{"type":"response.created"}""", unsupportedError),
            sse("""{"choices":[{"delta":{"content":"partial"}}]}""", unsupportedError),
            sse("""{"type":"response.output_text.delta","delta":"partial"}""", unsupportedError),
            sse("""{"type":"response.output_text.delta","delta":"partial"}"""),
            MockResponse().setResponseCode(404).setBody("""{"error":{"type":"model_not_found","message":"Not Found"}}"""),
            MockResponse().setResponseCode(404).setBody("""{"error":{"param":"model","message":"Not Found"}}"""),
            MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Responses does not support temperature"}}"""),
            sse("""{"type":"error","code":"rate_limit_exceeded","message":"Responses API is not supported"}"""),
            sse("""{"type":"error","param":"reasoning.effort","message":"Not supported by Responses"}"""),
            MockResponse().setHeader("Content-Type", "application/json").setBody("""{"choices":[]}"""),
            sse(),
            sse("{broken"),
        )
        for ((index, failure) in failures.withIndex()) MockWebServer().use { server ->
            server.enqueue(failure)
            server.enqueue(chatReply())
            val response = server.adapter(readTimeoutMs = 500).stream(request).toList()
            assertEquals(StreamChunk.Finish(FinishReason.ERROR), response.last(), "case $index")
            val error = response.filterIsInstance<StreamChunk.Error>().single().failure
            assertFalse(error.retryable, "AgentLoop must not replay case $index")
            if (index == 7) assertEquals(LlmErrorCode.NETWORK, error.code)
            assertEquals(1, server.requestCount, "case $index")
        }
    }

    @Test fun postRedirectDoesNotForwardCredentialsOrFallback() = runBlocking {
        MockWebServer().use { source -> MockWebServer().use { target ->
            target.enqueue(chatReply())
            source.enqueue(MockResponse().setResponseCode(307).setHeader("Location", target.url("/redirected")))
            val adapter = OpenAiCompatAdapter(OpenAiCompatConfig(
                baseUrl = "http://127.0.0.1:${source.port}/v1",
                apiKeyProvider = { "test-bearer" },
                extraHeaders = mapOf("X-Provider-Key" to "test-custom-key"),
            ))
            val result = adapter.stream(request).toList()
            assertEquals(307, result.filterIsInstance<StreamChunk.Error>().single().failure.rawStatus)
            assertEquals(StreamChunk.Finish(FinishReason.ERROR), result.last())
            val sent = assertNotNull(source.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("/v1/responses", sent.path)
            assertEquals("Bearer test-bearer", sent.getHeader("Authorization"))
            assertEquals("test-custom-key", sent.getHeader("X-Provider-Key"))
            assertEquals(1, source.requestCount)
            assertEquals(0, target.requestCount)
        } }
    }

    @Test fun stoppingChatFallbackCancelsTheCurrentCall() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val adapter = server.adapter(readTimeoutMs = 10_000)
            val chunks = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { adapter.stream(request).toList() }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                assertEquals("/v1/responses", server.takeRequest(2, TimeUnit.SECONDS)?.path)
                assertEquals("/v1/chat/completions", server.takeRequest(2, TimeUnit.SECONDS)?.path)
            }
            adapter.stop()
            assertEquals(StreamChunk.Finish(FinishReason.CANCELLED), withTimeout(2_000) { chunks.await() }.last())
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun stoppingPartialResponsesCancelsWithoutFallback() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse("""{"type":"response.output_text.delta","delta":"first"}""", unsupportedError)
                .throttleBody(80, 500, TimeUnit.MILLISECONDS))
            val adapter = server.adapter()
            val delta = CompletableDeferred<Unit>()
            val chunks = async { adapter.stream(request).onEach { if (it is StreamChunk.TextDelta) delta.complete(Unit) }.toList() }
            withTimeout(3_000) { delta.await() }
            adapter.stop()
            assertEquals(StreamChunk.Finish(FinishReason.CANCELLED), withTimeout(3_000) { chunks.await() }.last())
            assertEquals(1, server.requestCount)
        }
    }
}
