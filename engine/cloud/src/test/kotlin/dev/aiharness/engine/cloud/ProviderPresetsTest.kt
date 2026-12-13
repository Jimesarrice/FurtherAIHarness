package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import kotlin.test.*

class ProviderPresetsTest {
    @Test fun `presets have unique ids official HTTPS endpoints and model candidates`() {
        assertEquals(setOf("deepseek", "qianwen", "ark", "kimi", "zhipu", "huawei", "gemini"), ProviderPresets.all.map { it.id }.toSet())
        for (preset in ProviderPresets.all) {
            assertTrue(preset.baseUrl.startsWith("https://"))
            assertTrue(preset.docsUrl.startsWith("https://"))
            assertTrue(preset.modelIds.isNotEmpty())
            assertEquals(if (preset.id == "gemini") "gemini" else "openai", preset.apiType)
            assertEquals(preset.modelIds, ProviderCatalog.catalogCandidates(preset.baseUrl))
            assertNotNull(ProviderCatalog.matchProvider(preset.baseUrl))
        }
    }

    @Test fun `OpenAI compatible presets build chat URL bearer auth and selected model`() = runTest {
        for (preset in ProviderPresets.all.filter { it.protocol == ProviderProtocol.OPENAI }) {
            val sent = mutableListOf<Request>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                sent += chain.request()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", "text/event-stream")
                    .body(("data: {\"choices\":[{\"delta\":{\"content\":\"accepted\"},\"finish_reason\":null}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").toResponseBody("text/event-stream".toMediaType())).build()
            }.build()
            val adapter = OpenAiCompatAdapter(OpenAiCompatConfig(preset.baseUrl, { "fixture-key" }), client)
            val chunks = adapter.stream(GenerateRequest(model = preset.modelIds.first(),
                messages = listOf(ChatMessage(Role.USER, "Hello")), sampling = SamplingParams(maxTokens = 64),
                thinkingLevel = ThinkingLevel.OFF)).toList()
            val request = sent.single()
            assertEquals(preset.baseUrl + "/chat/completions", request.url.toString())
            assertEquals("Bearer fixture-key", request.header("Authorization"))
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            assertEquals(preset.modelIds.first(), Json.parseToJsonElement(body).jsonObject["model"]!!.jsonPrimitive.content)
            assertTrue(chunks.any { it is StreamChunk.TextDelta && it.text == "accepted" })
            assertFalse(chunks.any { it is StreamChunk.Error })
        }
    }

    @Test fun `Gemini preset selects native discovery and keeps the OpenAI compatibility URL`() {
        val preset = assertNotNull(ProviderPresets.byId("gemini"))
        assertEquals("https://generativelanguage.googleapis.com/v1beta", preset.baseUrl)
        assertEquals(ProviderProtocol.GEMINI, preset.protocol)
        assertEquals(ProviderProtocol.GEMINI, ProviderCatalog.matchProvider(preset.baseUrl)?.protocol)
        val compatibilityUrl = preset.baseUrl + "/openai"
        assertEquals(ProviderProtocol.OPENAI, ProviderCatalog.matchProvider(compatibilityUrl)?.protocol)
        assertEquals(preset.modelIds, ProviderCatalog.catalogCandidates(compatibilityUrl))
    }

    @Test fun `missing model-list endpoint falls back to official candidates for all presets`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                .body("{}".toResponseBody()).build()
        }.build()
        for (preset in ProviderPresets.all) {
            val result = ModelDiscovery(client).discover(preset.baseUrl, preset.protocol, apiKeyProvider = { "fixture-key" })
            assertTrue(result.fromCatalog); assertFalse(result.manualFallback)
            assertEquals(preset.modelIds, result.models.map { it.id })
        }
    }
}
