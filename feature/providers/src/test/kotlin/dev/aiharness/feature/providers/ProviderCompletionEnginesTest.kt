package dev.aiharness.feature.providers

import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository as Providers
import dev.aiharness.core.data.settings.ProviderGenerationOptions
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.engine.cloud.ModelDiscovery
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ProviderCompletionEnginesTest {
    private val base = "https://api.example.invalid/v1"

    @Test
    fun `stored protocol determines request path and explicit generation fields`() = runBlocking {
        val routes = mapOf(
            Providers.API_OPENAI to "/v1/chat/completions",
            Providers.API_OPENAI_CHAT_COMPLETIONS to "/v1/chat/completions",
            Providers.API_OPENAI_RESPONSES to "/v1/responses",
            Providers.API_ANTHROPIC to "/v1/messages",
            Providers.API_GEMINI to "/v1beta/models/fixture:streamGenerateContent",
        )
        for ((type, path) in routes) {
            val address = if (type == Providers.API_GEMINI) base.replace("/v1", "/v1beta") else base
            val provider = ProviderEntity("fixture", "Fixture", type, address, null, createdAt = 0,
                generationOptions = ProviderGenerationOptions(
                    temperature = 0f, maxOutputTokens = 32, presencePenalty = 0f, frequencyPenalty = -0.5f, seed = 0,
                ))
            val requests = mutableListOf<Request>()
            val engine = ProviderCompletionEngines.createSingleRequest(provider, "fixture-key") { client ->
                client.newBuilder().addInterceptor { chain ->
                    requests += chain.request()
                    response(chain.request(), 404, "{}")
                }.build()
            }
            engine.stream(request()).toList()
            val sent = requests.single()
            assertEquals(path, sent.url.encodedPath, type)
            val body = Buffer().also { sent.body!!.writeTo(it) }.readUtf8()
            assertContains(body, "\"temperature\":0", message = type)
            assertFalse(body.contains("top_p"), type)
            assertFalse(body.contains("topP"), type)
            when (type) {
                Providers.API_OPENAI_CHAT_COMPLETIONS -> {
                    assertContains(body, "\"seed\":0")
                    assertContains(body, "\"presence_penalty\":0")
                    assertContains(body, "\"frequency_penalty\":-0.5")
                }
                Providers.API_GEMINI -> {
                    assertContains(body, "\"seed\":0")
                    assertContains(body, "\"presencePenalty\":0")
                    assertContains(body, "\"frequencyPenalty\":-0.5")
                }
                else -> {
                    assertFalse(body.contains("\"seed\""), type)
                    assertFalse(body.contains("\"presence_penalty\""), type)
                    assertFalse(body.contains("\"frequency_penalty\""), type)
                }
            }
            when (type) {
                Providers.API_GEMINI -> {
                    assertEquals("fixture-key", sent.header("x-goog-api-key"))
                    assertContains(body, "\"maxOutputTokens\":32")
                }
                Providers.API_OPENAI_RESPONSES -> assertContains(body, "\"max_output_tokens\":32")
                else -> assertContains(body, "\"max_tokens\":32")
            }
        }
    }

    @Test
    fun `official Gemini discovery uses native key header and normalizes model ids`() = runBlocking {
        val preset = dev.aiharness.engine.cloud.ProviderPresets.byId("gemini")!!
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/v1beta/models", request.url.encodedPath)
            assertEquals("fixture-key", request.header("x-goog-api-key"))
            assertNull(request.header("Authorization"))
            assertNull(request.url.query)
            response(request, 200, """{"models":[{"name":"models/gemini-fixture","supportedGenerationMethods":["generateContent"]}]}""")
        }.build()
        val result = CloudModelDiscoverer(ModelDiscovery(client)).discover(preset.baseUrl, preset.apiType, "fixture-key")
        assertEquals(listOf("gemini-fixture"), result.models.map { it.id })
        assertFalse(result.fromCatalog)
    }

    private fun request() = GenerateRequest(
        model = "fixture",
        messages = listOf(ChatMessage(Role.USER, "Fixture")),
        sampling = SamplingParams(maxTokens = 0),
    )

    private fun response(request: Request, code: Int, body: String): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
        .body(body.toResponseBody()).build()
}
