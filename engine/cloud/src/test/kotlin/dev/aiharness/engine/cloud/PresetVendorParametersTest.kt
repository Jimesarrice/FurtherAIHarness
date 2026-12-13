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

class PresetVendorParametersTest {
    private suspend fun payload(base: String, model: String, level: ThinkingLevel): JsonObject {
        var sent: String? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath.endsWith("/responses")) {
                return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                    .body("Not Found".toResponseBody()).build()
            }
            sent = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{\"choices\":[{\"message\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}".toResponseBody("application/json".toMediaType())).build()
        }.build()
        val request = GenerateRequest(model = model, thinkingLevel = level,
            messages = listOf(ChatMessage(Role.USER, "test"), ChatMessage(Role.ASSISTANT, "", reasoning = "unchanged reasoning", toolCalls = listOf(ToolCallRef("call", "lookup", "{}"))), ChatMessage(Role.TOOL, "value", toolCallId = "call")),
            sampling = SamplingParams(temperature = 0.2f, topP = 0.8f, presencePenalty = 0.5f, frequencyPenalty = 0.4f, maxTokens = 64))
        val result = OpenAiCompatAdapter(OpenAiCompatConfig(base, { "fixture" }), client).stream(request).toList()
        assertFalse(result.any { it is StreamChunk.Error }, result.toString())
        return Json.parseToJsonElement(sent!!).jsonObject
    }

    @Test fun `Kimi K3 omits fixed sampling and maps all effort values to supported set`() = runTest {
        for (level in ThinkingLevel.entries) {
            val body = payload("https://api.moonshot.cn/v1", "kimi-k3.1-pro", level)
            for (key in listOf("temperature", "top_p", "presence_penalty", "frequency_penalty")) assertNull(body[key])
            val expected = when (level) {
                ThinkingLevel.DEFAULT -> null
                ThinkingLevel.OFF, ThinkingLevel.LOW -> "low"
                ThinkingLevel.MEDIUM, ThinkingLevel.HIGH -> "high"
                ThinkingLevel.VERY_HIGH, ThinkingLevel.MAX -> "max"
            }
            assertEquals(expected, body["reasoning_effort"]?.jsonPrimitive?.content)
            assertEquals("unchanged reasoning", body["messages"]!!.jsonArray[1].jsonObject["reasoning_content"]!!.jsonPrimitive.content)
        }
    }

    @Test fun `GLM 5_3 official and Huawei endpoints never send unsupported medium none or xhigh`() = runTest {
        for (base in listOf("https://open.bigmodel.cn/api/paas/v4", "https://api.modelarts-maas.com/openai/v1")) {
            for (level in ThinkingLevel.entries) {
                val body = payload(base, "glm-5.3", level)
                assertTrue(body["reasoning_effort"]?.jsonPrimitive?.content in setOf(null, "low", "high", "max"))
                assertEquals(0.2f, body["temperature"]!!.jsonPrimitive.float)
            }
        }
    }

    @Test fun `custom gateway parameters and hidden reasoning remain unchanged`() = runTest {
        val body = payload("https://custom.example/v1", "kimi-k3.1-pro", ThinkingLevel.MEDIUM)
        assertEquals(0.2f, body["temperature"]!!.jsonPrimitive.float)
        assertEquals("medium", body["reasoning_effort"]!!.jsonPrimitive.content)
        assertNull(body["messages"]!!.jsonArray[1].jsonObject["reasoning_content"])
    }

    @Test fun `strict model capability controls only expose low high max`() {
        for (id in listOf("kimi-k3.1-pro", "kimi-k3.1-pro-highspeed", "glm-5.3")) {
            val spec = ProviderCatalog.guessCapabilities(id).thinking
            assertEquals(listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX), spec.levels)
            assertEquals(ThinkingLevel.HIGH, spec.defaultLevel)
            assertFalse(spec.supports(ThinkingLevel.OFF))
        }
    }
}
