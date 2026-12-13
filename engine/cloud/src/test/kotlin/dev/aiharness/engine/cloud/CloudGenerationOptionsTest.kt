package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CloudGenerationOptionsTest {
    private val configured = CloudGenerationOptions(
        temperature = 0f, topP = 0.8f, topK = 30, maxOutputTokens = 2000,
        presencePenalty = 0.5f, frequencyPenalty = -0.5f, seed = 0,
    )
    private val request = GenerateRequest(
        model = "gpt-4o",
        messages = listOf(ChatMessage(Role.USER, "test")),
        thinkingLevel = ThinkingLevel.DEFAULT,
    )
    private val optionalFields = listOf("temperature", "top_p", "top_k", "presence_penalty", "frequency_penalty", "seed")

    @Test fun explicitProtocolsNeverFallback() = runBlocking {
        val responsesError = """{"type":"error","code":"unsupported_endpoint","message":"Responses API is not supported"}"""
        for ((chat, status, error) in listOf(
            Triple(true, 404, "Not Found"),
            Triple(false, 404, "Not Found"),
            Triple(false, 200, responsesError),
        )) {
            val sent = mutableListOf<Request>()
            val client = client { http ->
                sent += http
                if (status == 200) fixture(http, error) else reply(http, status, error)
            }
            val adapter = OpenAiCompatAdapter(OpenAiCompatConfig(
                baseUrl = "https://api.deepseek.com/v1", chatCompletionsOnly = chat, responsesOnly = !chat,
            ), client)
            val chunks = adapter.stream(request).toList()
            assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
            assertEquals(if (chat) "/v1/chat/completions" else "/v1/responses", sent.single().url.encodedPath)
        }
        assertFailsWith<IllegalArgumentException> {
            OpenAiCompatConfig("https://api.openai.com/v1", chatCompletionsOnly = true, responsesOnly = true)
        }
        Unit
    }

    @Test fun openAiSerializesOnlyProtocolFieldsAndPreservesRequestCap() = runBlocking {
        for (chat in listOf(true, false)) {
            val empty = openAiBody(chat, CloudGenerationOptions(), request)
            (optionalFields + listOf("max_tokens", "max_completion_tokens", "max_output_tokens")).forEach { assertNull(empty[it], it) }

            val body = openAiBody(chat, configured, request.copy(sampling = SamplingParams(maxTokens = 600)))
            val cap = if (chat) "max_completion_tokens" else "max_output_tokens"
            assertEquals(600, body.getValue(cap).jsonPrimitive.int)
            assertEquals(0f, body.getValue("temperature").jsonPrimitive.float)
            assertEquals(0.8f, body.getValue("top_p").jsonPrimitive.float)
            assertNull(body["max_tokens"])
            assertNull(body["top_k"])
            val chatFields = listOf("presence_penalty", "frequency_penalty", "seed")
            if (chat) {
                assertEquals(0.5f, body.getValue("presence_penalty").jsonPrimitive.float)
                assertEquals(-0.5f, body.getValue("frequency_penalty").jsonPrimitive.float)
                assertEquals(0, body.getValue("seed").jsonPrimitive.int)
            } else chatFields.forEach { assertNull(body[it], it) }
        }
        val legacy = openAiBody(true, null, request.copy(sampling = SamplingParams(maxTokens = 50)),
            baseUrl = "https://gateway.example.com/v1")
        assertEquals(50, legacy.getValue("max_tokens").jsonPrimitive.int)
        assertEquals(0.7f, legacy.getValue("temperature").jsonPrimitive.float)
    }

    @Test fun openAiReasoningModelsOmitIncompatibleSampling() = runBlocking {
        for (chat in listOf(true, false)) {
            val reasoning = request.copy(model = "gpt-5.5", thinkingLevel = ThinkingLevel.HIGH)
            val body = openAiBody(chat, configured, reasoning)
            optionalFields.forEach { assertNull(body[it], it) }
            val effort = if (chat) body.getValue("reasoning_effort") else body.getValue("reasoning").jsonObject.getValue("effort")
            assertEquals("high", effort.jsonPrimitive.content)
            val off = openAiBody(chat, configured, reasoning.copy(thinkingLevel = ThinkingLevel.OFF))
            assertEquals(0f, off.getValue("temperature").jsonPrimitive.float)
        }
    }

    @Test fun anthropicRequiresLimitAndOmitsSamplingForThinkingAndModernModels() = runBlocking {
        val old = request.copy(model = "claude-haiku-4-5", modelMaxOutput = 4096)
        val empty = anthropicBody(CloudGenerationOptions(), old)
        assertEquals(4096, empty.getValue("max_tokens").jsonPrimitive.int)
        optionalFields.forEach { assertNull(empty[it], it) }

        val capped = old.copy(sampling = SamplingParams(maxTokens = 1700))
        val explicit = anthropicBody(configured.copy(topP = null), capped)
        assertEquals(1700, explicit.getValue("max_tokens").jsonPrimitive.int)
        assertEquals(0f, explicit.getValue("temperature").jsonPrimitive.float)
        assertEquals(30, explicit.getValue("top_k").jsonPrimitive.int)
        assertEquals(0.8f, anthropicBody(configured.copy(temperature = null), capped).getValue("top_p").jsonPrimitive.float)

        val budget = anthropicBody(configured, capped.copy(thinkingLevel = ThinkingLevel.HIGH))
        assertEquals(1700, budget.getValue("max_tokens").jsonPrimitive.int)
        assertEquals(1699, budget.getValue("thinking").jsonObject.getValue("budget_tokens").jsonPrimitive.int)
        optionalFields.forEach { assertNull(budget[it], it) }

        val modern = anthropicBody(configured, capped.copy(model = "claude-opus-4-7", thinkingLevel = ThinkingLevel.OFF))
        optionalFields.forEach { assertNull(modern[it], it) }
        val alwaysOn = anthropicBody(configured, capped.copy(model = "claude-opus-5-5", thinkingLevel = ThinkingLevel.OFF))
        assertNull(alwaysOn["thinking"])
        val newVersion = anthropicBody(configured, capped, version = "2026-10-21")
        optionalFields.forEach { assertNull(newVersion[it], it) }
    }

    private suspend fun openAiBody(
        chat: Boolean, generation: CloudGenerationOptions?, request: GenerateRequest,
        baseUrl: String = "https://api.openai.com/v1",
    ): JsonObject {
        val sent = mutableListOf<Request>()
        val client = client {
            sent += it
            fixture(it, if (chat) """{"choices":[{"finish_reason":"stop"}]}""" else """{"type":"response.completed"}""")
        }
        val config = OpenAiCompatConfig(baseUrl, chatCompletionsOnly = chat, responsesOnly = !chat, generation = generation)
        assertEquals(StreamChunk.Finish(FinishReason.STOP), OpenAiCompatAdapter(config, client).stream(request).toList().last())
        return body(sent.single())
    }

    private suspend fun anthropicBody(
        generation: CloudGenerationOptions, request: GenerateRequest, version: String = "2023-06-01",
    ): JsonObject {
        val sent = mutableListOf<Request>()
        val client = client {
            sent += it
            fixture(it, """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""", """{"type":"message_stop"}""")
        }
        val config = AnthropicConfig("https://api.anthropic.com/v1", thinkingForm = AnthropicThinkingForm.BUDGET,
            generation = generation, anthropicVersion = version)
        assertEquals(StreamChunk.Finish(FinishReason.STOP), AnthropicAdapter(config, client).stream(request).toList().last())
        assertEquals("/v1/messages", sent.single().url.encodedPath)
        return body(sent.single())
    }

    private fun body(request: Request): JsonObject =
        Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject

    private fun client(reply: (Request) -> Response) = OkHttpClient.Builder().addInterceptor { reply(it.request()) }.build()

    private fun fixture(request: Request, vararg events: String): Response =
        reply(request, 200, events.joinToString("") { "data: $it\n\n" }, "text/event-stream")

    private fun reply(request: Request, status: Int, data: String, contentType: String = "text/plain"): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .body(data.toResponseBody(contentType.toMediaType())).build()
}
