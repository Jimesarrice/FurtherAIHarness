package dev.aiharness.engine.bmoe

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LocalRepetitionFilter
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.engine.cloud.OpenAiCompatAdapter
import dev.aiharness.engine.cloud.OpenAiCompatConfig
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Test

class BmoeCpuSafetyTest {
    @Test fun `CPU child does not inherit the ungated HTP hook or debugger`() {
        val environment = mutableMapOf(
            "Q4_HTP_MODULE" to "/synthetic/not-a-library",
            "ADSP_LIBRARY_PATH" to "/synthetic/dsp",
            "GGML_HEXAGON_DEVICES" to "HTP0",
            "GGML_HEXAGON_PROFILE" to "1",
            "LD_LIBRARY_PATH" to "/synthetic/inherited",
            "PATH" to "/synthetic/bin",
        )
        BmoePlanner.configureCpuEnvironment(environment, "/synthetic/private-libraries")
        assertEquals(mapOf("PATH" to "/synthetic/bin", "LD_LIBRARY_PATH" to "/synthetic/private-libraries"), environment)
    }

    @Test fun `ready status distinguishes local CPU from LAN share mode`() {
        assertTrue(BmoePlanner.cpuReadyMessage(BmoeProfile.QWEN4_35B, false).startsWith("CPU"))
        assertEquals("局域网 API 已就绪", BmoePlanner.cpuReadyMessage(BmoeProfile.QWEN4_35B, true))
    }

    @Test fun `stale ready child is rejected before any POST reaches the socket peer`() {
        withLoopback(current = { false }, respond = { it.sendResponseHeaders(500, -1) }) { adapter, posts ->
            assertFailedOnce(stream(adapter), posts, expectedPosts = 0)
        }
    }

    @Test fun `HTTP 503 with immediate retry hint gets exactly one user POST`() {
        withLoopback(respond = {
            it.responseHeaders.set("Retry-After", "0")
            it.sendResponseHeaders(503, -1)
        }) { adapter, posts ->
            assertFailedOnce(stream(adapter), posts)
        }
    }

    @Test fun `stream cut after text keeps the partial answer and never replays the POST`() {
        withLoopback(respond = { exchange ->
            val prefix = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"partial\"}}]}\n\n".toByteArray()
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, prefix.size.toLong() + 1) // Disconnect before promised byte.
            exchange.responseBody.write(prefix)
        }) { adapter, posts ->
            val chunks = stream(adapter)
            assertEquals("partial", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
            assertFailedOnce(chunks, posts)
        }
    }

    @Test fun `legacy structured SSE preserves repeated-index fragments and requires tool finish`() {
        val schema = ToolSchema("doc_write", "Synthetic writer", """{"type":"object"}""")
        val args = """{"title":"QA","content":"exact"}"""
        for (reason in listOf("tool_calls", "length", "stop")) {
            withLoopback(respond = { exchange ->
                val payloads = listOf(
                    """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"qa","function":{"name":"doc_write","arguments":""}},{"index":0,"function":{"arguments":"{"}}]}}]}""",
                    """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"title\":\"QA\",\"content\":\"exact\"}"}}]}}]}""",
                    """{"choices":[{"index":0,"delta":{},"finish_reason":"$reason"}]}""",
                    "[DONE]",
                )
                val body = payloads.joinToString("") { "data: $it\n\n" }.toByteArray()
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.write(body)
            }, inspectRequest = { body ->
                val request = kotlinx.serialization.json.Json.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject
                val tools = request["tools"] as kotlinx.serialization.json.JsonArray
                val function = (tools.single() as kotlinx.serialization.json.JsonObject)["function"] as kotlinx.serialization.json.JsonObject
                assertEquals(kotlinx.serialization.json.JsonPrimitive("doc_write"), function["name"])
            }) { adapter, posts ->
                val calls = BmoeToolCalls(setOf(schema.name))
                val chunks = stream(adapter, listOf(schema)).flatMap(calls::accept)
                assertEquals(1, posts.get())
                assertTrue(chunks.none { it is StreamChunk.Error })
                val complete = chunks.filterIsInstance<StreamChunk.BlockEnd>().mapNotNull { it.block as? ContentBlock.ToolCall }
                val deltas = chunks.filterIsInstance<StreamChunk.ToolCallDelta>()
                if (reason == "tool_calls") {
                    assertEquals(ContentBlock.ToolCall("qa", "doc_write", args), complete.single())
                    assertEquals(args, deltas.single().argsDelta)
                } else {
                    assertTrue(complete.isEmpty())
                    assertTrue(deltas.isEmpty())
                }
            }
        }
    }

    private fun assertFailedOnce(chunks: List<StreamChunk>, posts: AtomicInteger, expectedPosts: Int = 1) {
        assertFalse(chunks.filterIsInstance<StreamChunk.Error>().single().failure.retryable)
        assertEquals(FinishReason.ERROR, chunks.filterIsInstance<StreamChunk.Finish>().single().reason)
        assertEquals(expectedPosts, posts.get())
    }

    private fun stream(adapter: OpenAiCompatAdapter, tools: List<ToolSchema> = emptyList()): List<StreamChunk> = runBlocking {
        withTimeout(6_000) {
            val guard = LocalRepetitionFilter()
            adapter.stream(GenerateRequest(model = "synthetic", messages = listOf(ChatMessage(Role.USER, "test")), tools = tools))
                .toList().flatMap(guard::accept)
        }
    }

    private fun withLoopback(
        current: () -> Boolean = { true },
        respond: (LoopbackTestServer.Exchange) -> Unit,
        inspectRequest: (String) -> Unit = {},
        verify: (OpenAiCompatAdapter, AtomicInteger) -> Unit,
    ) {
        val posts = AtomicInteger()
        val server = LoopbackTestServer { exchange ->
            if (exchange.requestMethod == "POST") posts.incrementAndGet()
            inspectRequest(exchange.requestBody.decodeToString())
            respond(exchange)
        }
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).readTimeout(2, TimeUnit.SECONDS).build()
        try {
            val config = OpenAiCompatConfig(baseUrl = "http://127.0.0.1:${server.port}/v1", useChatTemplateThinking = true)
            val owner = BmoeProcessOwnership()
            val ready = runBlocking { owner.withLifecycle { owner.publishReady("synthetic", owner.startChild { FixtureBmoeProcess() }) } }
            val guarded = singleBmoeExchange(client) { call ->
                if (current()) owner.trySubmit(ready, call::cancel) else null
            }
            verify(OpenAiCompatAdapter(config, guarded), posts)
        } finally {
            server.close()
            client.dispatcher.executorService.shutdownNow()
        }
    }
}
