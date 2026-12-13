package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ChatMedia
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeminiAdapterMockTest {
    @Test
    fun nativeRouteSendsSystemHistoryImagesVideoAndToolsWithProviderDefaults() = runBlocking {
        MockWebServer().use { server ->
            val video = Files.createTempFile("gemini-test-", ".mp4")
            try {
                Files.write(video, byteArrayOf(1, 2, 3, 4))
                val path = video.toString()
                val schema = ToolSchema("lookup", "Look up a fixture", """{"type":"object","properties":{"query":{"type":"string"}}}""")
                server.enqueue(sse(stop))
                val engine = adapter(server, path = "/gateway")
                val chunks = engine.stream(request.copy(
                    model = "models/gemini-3-flash-preview",
                    messages = listOf(
                        ChatMessage(Role.SYSTEM, "first"), ChatMessage(Role.SYSTEM, "second"),
                        ChatMessage(Role.USER, "old question"), ChatMessage(Role.ASSISTANT, "old answer", reasoning = "private summary"),
                        ChatMessage(Role.USER, "new question", imagePaths = listOf(png), media = listOf(
                            ChatMedia(png, "image/png"), ChatMedia(path, "video/mp4"),
                        )),
                    ),
                    imagePaths = listOf(png),
                    tools = listOf(schema),
                    modelMaxOutput = 65_536,
                )).toList()

                assertEquals(StreamChunk.Finish(FinishReason.STOP), chunks.last())
                val recorded = server.recorded()
                assertEquals("POST", recorded.method)
                assertEquals("/gateway/v1beta/models/gemini-3-flash-preview:streamGenerateContent?alt=sse", recorded.path)
                assertEquals(key, recorded.getHeader("x-goog-api-key"))
                assertEquals("text/event-stream", recorded.getHeader("Accept"))
                assertNull(recorded.getHeader("Authorization"))
                val body = recorded.json()
                assertFalse(key in body.toString())
                assertFalse("generationConfig" in body)
                assertEquals("first\n\nsecond", body.getValue("systemInstruction").jsonObject.parts().single().string("text"))
                val history = body.contents()
                assertEquals(listOf("user", "model", "user"), history.map { it.string("role") })
                assertEquals(listOf("old answer"), history[1].parts().map { it.string("text") })
                val current = history[2].parts()
                assertEquals(3, current.size)
                assertEquals("new question", current[0].string("text"))
                assertEquals(Json.parseToJsonElement("""{"mimeType":"image/png","data":"iVBORw0KGgo="}"""), current[1]["inlineData"])
                assertEquals(Json.parseToJsonElement("""{"mimeType":"video/mp4","data":"AQIDBA=="}"""), current[2]["inlineData"])
                val declaration = body.getValue("tools").jsonArray.single().jsonObject
                    .getValue("functionDeclarations").jsonArray.single().jsonObject
                assertEquals("lookup", declaration.string("name"))
                assertEquals(Json.parseToJsonElement(schema.parametersJson), declaration["parametersJsonSchema"])
            } finally {
                Files.deleteIfExists(video)
            }
        }
    }

    @Test
    fun discoveryAndStreamingShareTheExplicitOrDefaultVersion() = runBlocking {
        MockWebServer().use { server ->
            val models = """{"models":[{"name":"models/${request.model}","supportedGenerationMethods":["generateContent"]}]}"""
            for ((configured, expected) in listOf(
                "/" to "/v1beta",
                "/gateway" to "/gateway/v1beta",
                "/gateway/v1/" to "/gateway/v1",
                "/gateway/v1beta/" to "/gateway/v1beta",
            )) {
                val base = server.url(configured).toString()
                server.enqueue(MockResponse().setBody(models))
                server.enqueue(sse(stop))
                val discovered = ModelDiscovery().discover(base, ProviderProtocol.GEMINI, { key })
                assertEquals(server.url(expected).toString(), discovered.baseUrlUsed)
                assertEquals(request.model, discovered.models.single().id)
                assertEquals("$expected/models", server.recorded().path)
                val chunks = GeminiAdapter(GeminiConfig(base, { key })).stream(request).toList()
                assertEquals(StreamChunk.Finish(FinishReason.STOP), chunks.last())
                assertEquals("$expected/models/${request.model}:streamGenerateContent?alt=sse", server.recorded().path)
            }
        }
    }

    @Test
    fun sendsOnlyExplicitSamplingAndEnforcesTheSmallerOutputCap() = runBlocking {
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(sse(stop)) }
            val configured = adapter(server, generation = CloudGenerationOptions(
                temperature = 0f, topP = 0.9f, topK = 32, maxOutputTokens = 2048,
                presencePenalty = 0f, frequencyPenalty = 0.1f, seed = 0,
            ))
            configured.stream(request.copy(sampling = SamplingParams(maxTokens = 512, stopSequences = listOf("<end>")))).toList()
            configured.stream(request.copy(sampling = SamplingParams(maxTokens = 4096))).toList()
            adapter(server).stream(request.copy(sampling = SamplingParams(maxTokens = 256))).toList()
            val first = server.recorded().json().getValue("generationConfig").jsonObject
            val expected = Json.parseToJsonElement("""{"temperature":0.0,"topP":0.9,"topK":32,"maxOutputTokens":512,"presencePenalty":0.0,"frequencyPenalty":0.1,"seed":0,"stopSequences":["<end>"]}""")
            assertEquals(expected, first)
            assertEquals(2048, server.recorded().json().getValue("generationConfig").jsonObject.count("maxOutputTokens"))
            assertEquals(Json.parseToJsonElement("""{"maxOutputTokens":256}"""), server.recorded().json()["generationConfig"])
        }
    }

    @Test
    fun streamsTextAndThoughtsAndNormalizesFinalUsage() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(
                candidate("""{"thought":true,"text":"检查"}"""),
                candidate("""{"text":"你"}"""),
                candidate("""{"text":"好"}"""),
                candidate("""{"text":"","thoughtSignature":"tail-sig=="}""", "STOP"),
                """{"usageMetadata":{"promptTokenCount":20,"cachedContentTokenCount":5,"toolUsePromptTokenCount":2,"candidatesTokenCount":3,"thoughtsTokenCount":7,"totalTokenCount":32}}""",
            ))
            val engine = adapter(server)
            val chunks = engine.stream(request.copy(thinkingLevel = ThinkingLevel.MEDIUM)).toList()
            assertEquals("检查", chunks.filterIsInstance<StreamChunk.ReasoningDelta>().joinToString("") { it.text })
            assertEquals("你好", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
            for ((index, group) in chunks.dropLast(2).chunked(3).withIndex()) {
                assertEquals(index, (group.first() as StreamChunk.BlockStart).index)
                assertEquals(index, (group.last() as StreamChunk.BlockEnd).index)
            }
            assertEquals(StreamChunk.Usage(TokenUsage(17, 3, 7, 5, 0, true)), chunks[chunks.lastIndex - 1])
            assertEquals(StreamChunk.Finish(FinishReason.STOP), chunks.last())
            assertFalse("tail-sig" in chunks.toString())
            assertEquals(Json.parseToJsonElement("""{"includeThoughts":true,"thinkingLevel":"MEDIUM"}"""),
                server.recorded().json().getValue("generationConfig").jsonObject["thinkingConfig"])

            server.enqueue(sse(stop))
            engine.stream(request.copy(messages = request.messages + listOf(
                ChatMessage(Role.ASSISTANT, "你好", reasoning = "检查"), ChatMessage(Role.USER, "continue"),
            ))).toList()
            assertEquals(Json.parseToJsonElement("""[{"thought":true,"text":"检查"},{"text":"你"},{"text":"好"},{"text":"","thoughtSignature":"tail-sig=="}]"""),
                server.recorded().json().contents()[1]["parts"])
        }
    }

    @Test
    fun replaysOriginalPartsAcrossParallelSequentialAndUserTurns() = runBlocking {
        MockWebServer().use { server ->
            val firstParts = """{"text":"check"},{"functionCall":{"name":"lookup","args":{"x":1}},"thoughtSignature":"first=="},{"functionCall":{"id":"wire-b","name":"lookup"}}"""
            val nextParts = """{"functionCall":{"id":"wire-c","name":"lookup","args":{}},"thoughtSignature":"second=="}"""
            val finalParts = """{"text":"finished"},{"text":"","thoughtSignature":"answer=="}"""
            server.enqueue(sse(candidate(firstParts, "STOP")))
            server.enqueue(sse(candidate(nextParts, "STOP")))
            server.enqueue(sse(candidate(finalParts, "STOP")))
            server.enqueue(sse(stop))

            val input = request.copy(sessionId = UUID.randomUUID().toString())
            val first = adapter(server).stream(input).toList()
            val firstCalls = first.calls()
            assertEquals(StreamChunk.Finish(FinishReason.TOOL_CALLS), first.last())
            assertTrue(firstCalls[0].id.isNotBlank())
            assertEquals("wire-b", firstCalls[1].id)
            val firstAssistant = ChatMessage(Role.ASSISTANT, "check", toolCalls = firstCalls)
            val afterParallel = input.copy(messages = input.messages + listOf(
                firstAssistant,
                ChatMessage(Role.TOOL, "failed", toolCallId = firstCalls[1].id, toolResultIsError = true),
                ChatMessage(Role.TOOL, """{"value":1}""", toolCallId = firstCalls[0].id),
            ))
            val second = adapter(server).stream(afterParallel).toList()
            assertEquals(StreamChunk.Finish(FinishReason.TOOL_CALLS), second.last())
            val secondCalls = second.calls()
            val afterSequential = afterParallel.copy(messages = afterParallel.messages + listOf(
                ChatMessage(Role.ASSISTANT, "", toolCalls = secondCalls),
                ChatMessage(Role.TOOL, "done", toolCallId = secondCalls.single().id),
            ))
            assertEquals(StreamChunk.Finish(FinishReason.STOP), adapter(server).stream(afterSequential).toList().last())
            adapter(server).stream(afterSequential.copy(messages = afterSequential.messages + listOf(
                ChatMessage(Role.ASSISTANT, "finished"), ChatMessage(Role.USER, "another question"),
            ))).toList()

            server.recorded()
            val secondRequest = server.recorded().json().contents()
            assertEquals(Json.parseToJsonElement("[$firstParts]"), secondRequest[1]["parts"])
            assertEquals("user", secondRequest[2].string("role"))
            val responses = secondRequest[2].parts().map { it.getValue("functionResponse").jsonObject }
            assertNull(responses[0]["id"])
            assertEquals("wire-b", responses[1].string("id"))
            assertEquals(Json.parseToJsonElement("""{"output":{"value":1}}"""), responses[0]["response"])
            assertEquals(Json.parseToJsonElement("""{"error":"failed"}"""), responses[1]["response"])
            val thirdRequest = server.recorded().json().contents()
            assertEquals(Json.parseToJsonElement("[$firstParts]"), thirdRequest[1]["parts"])
            assertEquals(Json.parseToJsonElement("[$nextParts]"), thirdRequest[3]["parts"])
            val sequentialResponse = thirdRequest[4].parts().single().getValue("functionResponse").jsonObject
            assertEquals("wire-c", sequentialResponse.string("id"))
            assertEquals(Json.parseToJsonElement("""{"output":"done"}"""), sequentialResponse["response"])
            assertEquals(Json.parseToJsonElement("[$finalParts]"), server.recorded().json().contents()[5]["parts"])
        }
    }

    @Test
    fun cachedSignaturesFollowTheSessionCredentialAndUnchangedHistory() = runBlocking {
        MockWebServer().use { server ->
            val privateParts = """{"functionCall":{"id":"wire-a","name":"lookup","args":{"private":"value"}},"thoughtSignature":"private-signature"}"""
            server.enqueue(sse(candidate(privateParts, "STOP")))
            repeat(3) { server.enqueue(sse(stop)) }
            val input = request.copy(sessionId = UUID.randomUUID().toString())
            val calls = adapter(server).stream(input).toList().calls()
            val result = ChatMessage(Role.TOOL, "done", toolCallId = calls.single().id)
            val history = input.copy(messages = input.messages + listOf(ChatMessage(Role.ASSISTANT, "", toolCalls = calls), result))
            adapter(server).stream(history.copy(sessionId = UUID.randomUUID().toString())).toList()
            adapter(server, apiKey = "other-test-key").stream(history).toList()
            val redacted = calls.map { it.copy(argumentsJson = "{}") }
            adapter(server).stream(input.copy(messages = input.messages + listOf(
                ChatMessage(Role.ASSISTANT, "", toolCalls = redacted), result,
            ))).toList()

            server.recorded()
            repeat(3) { index ->
                val modelPart = server.recorded().json().contents()[1].parts().single()
                assertEquals("skip_thought_signature_validator", modelPart.string("thoughtSignature"))
                if (index == 2) assertEquals(JsonObject(emptyMap()), modelPart.getValue("functionCall").jsonObject["args"])
            }
        }
    }

    @Test
    fun mapsMaxTokensAndRejectsMissingFinishMalformedAndBlockedStreams() = runBlocking {
        MockWebServer().use { server ->
            val tool = """{"functionCall":{"name":"lookup","args":{}}}"""
            server.enqueue(sse(candidate("""{"text":"partial"},$tool""", "MAX_TOKENS")))
            val lengthChunks = adapter(server).stream(request).toList()
            assertEquals("partial", lengthChunks.filterIsInstance<StreamChunk.TextDelta>().single().text)
            assertEquals(StreamChunk.Finish(FinishReason.LENGTH), lengthChunks.last())
            assertTrue(lengthChunks.calls().isEmpty())
            val cases = listOf(
                sse(candidate(tool), "[DONE]") to LlmErrorCode.INFERENCE,
                sse(candidate(tool), "{bad-json") to LlmErrorCode.INFERENCE,
                sse(candidate("""{"functionCall":"broken"}""", "STOP")) to LlmErrorCode.INFERENCE,
                sse(candidate("""{"functionCall":{"name":"lookup","willContinue":true}}""", "STOP")) to LlmErrorCode.INFERENCE,
                sse(candidate(tool, "SAFETY")) to LlmErrorCode.INFERENCE,
                sse("""{"promptFeedback":{"blockReason":"SAFETY"}}""") to LlmErrorCode.INVALID_REQUEST,
                sse("""{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"$key"}}""") to LlmErrorCode.RATE_LIMIT,
                MockResponse().setBody("{}") to LlmErrorCode.INFERENCE,
            )
            for ((response, code) in cases) {
                server.enqueue(response)
                val chunks = adapter(server).stream(request).toList()
                assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
                assertEquals(code, chunks.filterIsInstance<StreamChunk.Error>().single().failure.code)
                assertTrue(chunks.calls().isEmpty())
                assertFalse(key in chunks.toString())
            }
        }
    }

    @Test
    fun classifiesHttpFailuresWithoutCredentialLeaksOrPostReplay() = runBlocking {
        MockWebServer().use { server ->
            val cases = listOf(400 to LlmErrorCode.INVALID_REQUEST, 401 to LlmErrorCode.AUTH,
                404 to LlmErrorCode.MODEL_NOT_FOUND, 429 to LlmErrorCode.RATE_LIMIT, 503 to LlmErrorCode.SERVER)
            for ((status, code) in cases) {
                server.enqueue(MockResponse().setResponseCode(status).setHeader("Retry-After", "0")
                    .setBody("""{"error":{"code":$status,"message":"echo $key"}}"""))
                val chunks = adapter(server).stream(request).toList()
                val failure = chunks.filterIsInstance<StreamChunk.Error>().single().failure
                assertEquals(status, failure.rawStatus)
                assertEquals(code, failure.code)
                assertFalse(failure.retryable)
                assertNull(failure.cause)
                assertFalse(key in chunks.toString())
                assertEquals(StreamChunk.Finish(FinishReason.ERROR), chunks.last())
                assertEquals(key, server.recorded().getHeader("x-goog-api-key"))
            }
            assertEquals(cases.size, server.requestCount)
        }
    }

    @Test
    fun sharesEndpointPolicyRejectsRedirectsAndDoesNotLeakInvalidHeaders() = runBlocking {
        for (url in listOf("http://example.org/v1beta", "https://user:$key@example.org/v1beta", "https://example.org/?key=$key")) {
            val failure = assertFailsWith<IllegalArgumentException> { GeminiConfig(url) }
            assertFalse(key in failure.toString())
        }
        MockWebServer().use { source -> MockWebServer().use { target ->
            source.enqueue(MockResponse().setResponseCode(307).setHeader("Location", target.url("/other")))
            target.enqueue(sse(stop))
            val inherited = OkHttpClient.Builder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1))).build()
            val config = GeminiConfig("http://127.0.0.1:${source.port}/v1beta/", { key })
            val chunks = GeminiAdapter(config, inherited).stream(request).toList()
            assertFalse(key in config.toString())
            assertEquals(307, chunks.filterIsInstance<StreamChunk.Error>().single().failure.rawStatus)
            val recorded = source.recorded()
            assertEquals("127.0.0.1:${source.port}", recorded.getHeader("Host"))
            assertEquals(key, recorded.getHeader("x-goog-api-key"))
            assertEquals(0, target.requestCount)

            val malformed = adapter(source, apiKey = "$key\ninvalid").stream(request).toList()
            assertEquals(LlmErrorCode.INVALID_REQUEST, malformed.filterIsInstance<StreamChunk.Error>().single().failure.code)
            assertFalse(key in malformed.toString())
            assertEquals(1, source.requestCount)
        } }
    }

    @Test
    fun stopAndCollectorCancellationReleaseTheSingleFlightSlot() = runBlocking {
        MockWebServer().use { server ->
            val engine = adapter(server)
            val cold = engine.stream(request)
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val first = async { cold.toList() }
            server.awaitRequest()
            val overlapping = cold.toList()
            assertEquals(LlmErrorCode.INVALID_REQUEST, overlapping.filterIsInstance<StreamChunk.Error>().single().failure.code)
            engine.stop()
            engine.stop()
            assertEquals(listOf(StreamChunk.Finish(FinishReason.CANCELLED)), withTimeout(5_000) { first.await() })

            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val second = async { cold.toList() }
            server.awaitRequest()
            second.cancelAndJoin()
            server.enqueue(sse(stop))
            assertEquals(StreamChunk.Finish(FinishReason.STOP), withTimeout(5_000) { cold.toList().last() })
            assertEquals(3, server.requestCount)
        }
    }

    private fun adapter(
        server: MockWebServer,
        path: String = "/v1beta/",
        apiKey: String = key,
        generation: CloudGenerationOptions = CloudGenerationOptions(),
    ) = GeminiAdapter(GeminiConfig(server.url(path).toString(), { apiKey }, generation),
        OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build())

    private fun candidate(parts: String, finish: String? = null): String {
        val reason = if (finish == null) "" else ",\"finishReason\":\"$finish\""
        return """{"candidates":[{"index":0,"content":{"role":"model","parts":[$parts]}$reason}]}"""
    }

    private fun sse(vararg events: String) = MockResponse().setHeader("Content-Type", "text/event-stream; charset=UTF-8")
        .setBody(events.joinToString("", prefix = ": keep-alive\r\n\r\n") { "data: $it\r\n\r\n" })

    private fun MockWebServer.recorded(): RecordedRequest = assertNotNull(takeRequest(5, TimeUnit.SECONDS))

    private suspend fun MockWebServer.awaitRequest(): RecordedRequest = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { recorded() }

    private fun RecordedRequest.json(): JsonObject = Json.parseToJsonElement(body.readUtf8()).jsonObject

    private fun JsonObject.contents(): List<JsonObject> = getValue("contents").jsonArray.map { it.jsonObject }

    private fun JsonObject.parts(): List<JsonObject> = (getValue("parts") as JsonArray).map { it.jsonObject }

    private fun List<StreamChunk>.calls(): List<ToolCallRef> = filterIsInstance<StreamChunk.BlockEnd>()
        .mapNotNull { it.block as? ContentBlock.ToolCall }.map { ToolCallRef(it.id, it.name, it.argumentsJson) }

    private companion object {
        const val key = "gemini-fixture-key"
        const val png = "data:image/png;base64,iVBORw0KGgo="
        const val stop = """{"candidates":[{"index":0,"finishReason":"STOP"}]}"""
        val request = GenerateRequest("gemini-3-flash-preview", listOf(ChatMessage(Role.USER, "question")), thinkingLevel = ThinkingLevel.DEFAULT)
    }
}
