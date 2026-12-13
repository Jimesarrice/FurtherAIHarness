package dev.aiharness.engine.cloud

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 模型发现归一 + 编排行为矩阵（MockWebServer + 离线拦截器，离线可复跑）。
 * 真实 Ollama 发现另见 [ModelDiscoveryEndToEndTest]。
 */
class ModelDiscoveryTest {

    private lateinit var server: MockWebServer
    private lateinit var discovery: ModelDiscovery

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
        discovery = ModelDiscovery()
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    @Test fun geminiDiscoveryPaginatesWithApiKeyAndNormalizesGenerativeModels() = runTest {
        server.enqueue(MockResponse().setBody("""
            {"models":[
              {"name":"models/gemini-3.5-flash","displayName":"Gemini Flash","inputTokenLimit":1048576,"outputTokenLimit":65536,"supportedGenerationMethods":["generateContent","countTokens"]},
              {"name":"models/gemini-embedding-001","supportedGenerationMethods":["embedContent"]},
              {"name":"models/","supportedGenerationMethods":["generateContent"]}
            ],"nextPageToken":"page+/="}
        """.trimIndent()))
        server.enqueue(MockResponse().setBody("""
            {"models":[
              {"name":"models/gemini-3.5-flash","supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-3.1-pro-preview","supportedGenerationMethods":["generateContent"]}
            ],"nextPageToken":"page+/="}
        """.trimIndent()))
        val base = server.url("/v1beta").toString()
        val result = discovery.discover(base, ProviderProtocol.GEMINI, { "fixture-google-key" })
        assertEquals(base, result.baseUrlUsed)
        assertFalse(result.fromCatalog)
        assertEquals(listOf("gemini-3.5-flash", "gemini-3.1-pro-preview"), result.models.map { it.id })
        assertEquals("Gemini Flash", result.models.first().displayName)
        assertEquals(1_048_576L, result.models.first().contextWindow)
        assertEquals(65_536L, result.models.first().maxOutput)
        val first = server.takeRequest()
        val second = server.takeRequest()
        for (request in listOf(first, second)) {
            assertEquals("GET", request.method)
            assertEquals("/v1beta/models", request.requestUrl?.encodedPath)
            assertEquals("fixture-google-key", request.getHeader("x-goog-api-key"))
            assertNull(request.getHeader("Authorization"))
            assertNull(request.requestUrl?.queryParameter("key"))
        }
        assertNull(first.requestUrl?.queryParameter("pageToken"))
        assertEquals("page+/=", second.requestUrl?.queryParameter("pageToken"))
        assertEquals(2, server.requestCount)
    }

    /** 离线客户端：拦截器对一切请求回 404，绝不触网（用于降级/兜底路径）。 */
    private fun offline404Client(): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(404).message("Not Found")
                .body("".toResponseBody(null))
                .build()
        }
        .build()

    // ── normalize：纯解析 ───────────────────────────────────────────────────

    @Test
    fun normalizeStandardDataArray() {
        val models = discovery.normalize("""{"object":"list","data":[{"id":"m1","owned_by":"library"},{"id":"m2"}]}""")
        assertEquals(listOf(DiscoveredModel("m1", null, null, "library"), DiscoveredModel("m2", null, null, null)), models)
    }

    @Test
    fun normalizeDataContextLength() {
        val models = discovery.normalize("""{"data":[{"id":"gpt-5.5","context_length":400000,"max_completion_tokens":128000}]}""")
        assertEquals(400_000, models.single().contextWindow)
        assertEquals(128_000, models.single().maxOutput)
    }

    @Test
    fun normalizeGatewayModelsMap() {
        val models = discovery.normalize("""{"models":{"m1":{"context_length":8192},"m2":{"limit":{"context":16384,"output":4096}}}}""")
        assertEquals(2, models.size)
        val byId = models.associateBy { it.id }
        assertEquals(8192, byId["m1"]!!.contextWindow)
        assertEquals(16384, byId["m2"]!!.contextWindow)
        assertEquals(4096, byId["m2"]!!.maxOutput)
    }

    @Test
    fun normalizeModelsArrayForm() {
        val models = discovery.normalize("""{"models":[{"id":"m1","context_window":32768}]}""")
        assertEquals(32768, models.single().contextWindow)
    }

    @Test
    fun normalizeCapacityFieldAliases() {
        val models = discovery.normalize("""{"data":[{"id":"m","max_context_length":65536,"top_provider":{"max_completion_tokens":8192}}]}""")
        assertEquals(65536, models.single().contextWindow)
        assertEquals(8192, models.single().maxOutput)
    }

    @Test
    fun normalizeAnthropicDisplayName() {
        val models = discovery.normalize("""{"data":[{"id":"claude-opus-4-6","display_name":"Claude Opus 4.6"}]}""")
        assertEquals("Claude Opus 4.6", models.single().ownedBy)
    }

    @Test
    fun normalizeSkipsMissingId() {
        val models = discovery.normalize("""{"data":[{"id":"ok"},{"owned_by":"x"}]}""")
        assertEquals(listOf("ok"), models.map { it.id })
    }

    @Test
    fun normalizeMalformedReturnsEmpty() {
        assertTrue(discovery.normalize("{broken").isEmpty())
        assertTrue(discovery.normalize("""{"unexpected":1}""").isEmpty())
        assertTrue(discovery.normalize("").isEmpty())
    }

    @Test
    fun normalizeOver4MiBReturnsEmpty() {
        val huge = """{"data":[{"id":"x","context_length":1}]}""" + " ".repeat(4 * 1024 * 1024)
        assertTrue(discovery.normalize(huge).isEmpty())
    }

    // ── discover：编排 + 认证 ───────────────────────────────────────────────

    @Test
    fun discoverOpenAiSendsBearer() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"m1"}]}"""))
        val result = discovery.discover(server.url("/v1").toString(), ProviderProtocol.OPENAI, { "sk-test" })
        assertFalse(result.manualFallback)
        assertFalse(result.fromCatalog)
        assertEquals(listOf("m1"), result.models.map { it.id })
        val recorded = server.takeRequest()
        assertEquals("/v1/models", recorded.path)
        assertEquals("Bearer sk-test", recorded.getHeader("Authorization"))
    }

    @Test
    fun discoverAnthropicSendsXApiKey() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"claude"}]}"""))
        val result = discovery.discover(server.url("/v1").toString(), ProviderProtocol.ANTHROPIC, { "sk-ant" })
        assertEquals(listOf("claude"), result.models.map { it.id })
        val recorded = server.takeRequest()
        assertEquals("/v1/models?limit=1000", recorded.path)
        assertEquals("sk-ant", recorded.getHeader("x-api-key"))
        assertEquals("2023-06-01", recorded.getHeader("anthropic-version"))
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test
    fun discoverRetriesAlternateBaseUrlOn404() = runTest {
        // 第一候选 /v1/models → 404；第二候选 /models → 200
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"m1"}]}"""))
        val result = discovery.discover(server.url("/v1").toString(), ProviderProtocol.OPENAI)
        assertEquals(listOf("m1"), result.models.map { it.id })
        assertEquals(server.url("").toString().trimEnd('/'), result.baseUrlUsed)
        assertEquals("/v1/models", server.takeRequest().path)
        assertEquals("/models", server.takeRequest().path)
    }

    @Test
    fun discover404UnknownProviderManualFallback() = runTest {
        val offline = ModelDiscovery(offline404Client())
        val result = offline.discover("https://unknown-gateway.example.com/v1", ProviderProtocol.OPENAI)
        assertTrue(result.manualFallback)
        assertTrue(result.models.isEmpty())
        assertFalse(result.fromCatalog)
    }

    @Test
    fun discoverKnownProviderFallsBackToCatalog() = runTest {
        // 离线 404，但 host 命中 OpenAI 内置目录 → 零网络候选（不触网）
        val offline = ModelDiscovery(offline404Client())
        val result = offline.discover("https://api.openai.com/v1", ProviderProtocol.OPENAI)
        assertFalse(result.manualFallback)
        assertTrue(result.fromCatalog)
        assertTrue(result.models.isNotEmpty())
        assertTrue(result.models.any { it.id.startsWith("gpt") })
    }

    @Test
    fun discoverParsesCapacityIntoModels() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"m1","context_length":131072,"max_output_tokens":32768}]}"""))
        val result = discovery.discover(server.url("/v1").toString(), ProviderProtocol.OPENAI)
        val m = result.models.single()
        assertEquals(131072, m.contextWindow)
        assertEquals(32768, m.maxOutput)
    }

    // ── capabilitiesFor：发现窗口覆盖猜测 ───────────────────────────────────

    @Test
    fun capabilitiesForDiscoveredWindowOverridesGuess() {
        val caps = discovery.capabilitiesFor(DiscoveredModel("claude-opus-4-6", contextWindow = 500_000))
        assertEquals(500_000, caps.contextWindow)
        assertTrue(caps.vision, "其余能力仍来自内置猜测")
    }

    @Test
    fun capabilitiesForNullWindowKeepsGuess() {
        val caps = discovery.capabilitiesFor(DiscoveredModel("gpt-5.5", contextWindow = null))
        assertEquals(400_000, caps.contextWindow)
    }

    @Test
    fun capabilitiesForUnknownModelConservative() {
        val caps = discovery.capabilitiesFor(DiscoveredModel("unknown-xyz", contextWindow = 8192))
        assertEquals(8192, caps.contextWindow)
        assertFalse(caps.thinking.supported)
    }

    @Test
    fun normalizeDeepSeekRichMetadata() {
        val body = """
            {"object":"list","data":[{"id":"deepseek-flash","object":"model","owned_by":"deepseek",
             "name":"DeepSeek-V4.1-Flash","context_window":1048576,"max_output_tokens":393216,
             "input_modalities":["text","image"],"output_modalities":["text"],
             "effort":{"supported_levels":["low","high","max"],"default_level":"high"},
             "api_capabilities":{"anthropic_messages":{"system_prompt_update":"in-history"}}}]}
        """.trimIndent()
        val m = discovery.normalize(body).single()
        assertEquals("DeepSeek-V4.1-Flash", m.displayName)
        assertEquals(listOf("text", "image"), m.inputModalities)
        assertEquals(listOf("low", "high", "max"), m.effortLevels)
        assertEquals("high", m.defaultEffort)
        assertEquals("in-history", m.systemPromptUpdate)
    }

    @Test
    fun capabilitiesForDeepSeekUsesMetadata() {
        val caps = discovery.capabilitiesFor(
            DiscoveredModel(
                id = "deepseek-flash",
                contextWindow = 1_048_576,
                maxOutput = 393_216,
                inputModalities = listOf("text", "image"),
                effortLevels = listOf("low", "high", "max"),
                defaultEffort = "high",
                systemPromptUpdate = "in-history",
            )
        )
        assertEquals(1_048_576, caps.contextWindow)
        assertEquals(393_216, caps.maxOutput)
        assertTrue(caps.vision)
        assertTrue(caps.fileIn)
        assertTrue(caps.tools)
        assertEquals(
            listOf(
                dev.aiharness.core.engine.ThinkingLevel.LOW,
                dev.aiharness.core.engine.ThinkingLevel.HIGH,
                dev.aiharness.core.engine.ThinkingLevel.MAX,
            ),
            caps.thinking.levels,
        )
        assertEquals(dev.aiharness.core.engine.ThinkingForm.EFFORT, caps.thinking.form)
        assertEquals(dev.aiharness.core.engine.ThinkingLevel.HIGH, caps.thinking.defaultLevel)
    }
}