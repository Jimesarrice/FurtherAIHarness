package dev.aiharness.agent

import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 联网工具（R14）：搜索后端解析（MockWebServer，本地测试服务器非生产代理）+ web_search 预算/引用 + read_url 安全拒绝。
 * 真实读取端到端另见 ReadUrlEndToEndTest（example.com）。
 */
class WebToolsTest {

    private lateinit var server: MockWebServer

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private class FakeBackend(private val results: List<SearchResult>) : SearchBackend {
        override val id = "fake"
        override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> = results
    }

    // ── 搜索后端解析 ────────────────────────────────────────────────────────

    @Test
    fun tavilyParsesResults() = runTest {
        server.enqueue(
            MockResponse().setBody("""{"results":[{"title":"T1","url":"https://a.com","content":"snippet1","published_date":"2026-01-01"}]}""")
        )
        val backend = TavilyBackend({ "key" }, baseUrl = server.url("/").toString())
        val results = backend.search("q", 5, null)
        assertEquals(1, results.size)
        assertEquals("T1", results[0].title)
        assertEquals("https://a.com", results[0].url)
        assertEquals("snippet1", results[0].snippet)
        assertEquals("2026-01-01", results[0].publishedDate)
        val recorded = server.takeRequest()
        assertEquals("/search", recorded.path)
        assertTrue(recorded.body.readUtf8().contains("\"query\":\"q\""))
    }

    @Test
    fun searxngParsesResults() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[{"title":"T1","url":"https://a.com","content":"s1"},{"title":"T2","url":"https://b.com","content":"s2"}]}"""))
        val backend = SearXNGBackend(server.url("/").toString())
        val results = backend.search("q", 5, null)
        assertEquals(2, results.size)
        assertEquals("T1", results[0].title)
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.startsWith("/search?q="))
        assertTrue(recorded.path!!.contains("format=json"))
    }

    @Test
    fun duckDuckGoParsesHtml() {
        val html = """
            <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fa.com&rut=abc">Title 1</a>
            <a class="result__snippet">Snippet 1</a>
            <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fb.com">Title 2</a>
            <a class="result__snippet">Snippet 2</a>
        """.trimIndent()
        val results = DuckDuckGoBackend().parseHtml(html, 5)
        assertEquals(2, results.size)
        assertEquals("Title 1", results[0].title)
        assertEquals("https://a.com", results[0].url)
        assertEquals("Snippet 1", results[0].snippet)
        assertEquals("https://b.com", results[1].url)
    }

    @Test
    fun tavilyHttpErrorThrows() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        val backend = TavilyBackend({ "bad" }, baseUrl = server.url("/").toString())
        val ex = runCatching { backend.search("q", 5, null) }.exceptionOrNull()
        assertTrue(ex is java.io.IOException)
    }

    @Test
    fun deniedFallbackNeverReceivesTaggedQuery() = runTest {
        MockWebServer().use { backup ->
            server.enqueue(MockResponse().setBody("""{"results":[]}"""))
            val backend = FallbackSearchBackend(
                TavilyBackend({ "test-key" }, baseUrl = server.url("/").toString()),
                SearXNGBackend(backup.url("/").toString()),
            )
            val checked = mutableListOf<String>()
            val privacy = OutboundPrivacy(setOf(LocalContentSource.DOCUMENT), "blocked") { recipient, _, _ ->
                checked += recipient.key
                recipient.label.startsWith("tavily")
            }
            assertFailsWith<OutboundPrivacyDenied> { withContext(privacy) { backend.search("private fixture", 3, null) } }
            assertEquals(2, checked.distinct().size)
            assertEquals(1, server.requestCount)
            assertEquals(0, backup.requestCount)
        }
    }

    @Test
    fun switchingAccountOnSameSearchEndpointDoesNotReuseGrant() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        var key = "fixture-account-a"
        val backend = TavilyBackend({ key }, baseUrl = server.url("/").toString())
        val checked = mutableListOf<String>()
        val privacy = OutboundPrivacy(setOf(LocalContentSource.DOCUMENT), "blocked") { recipient, _, _ ->
            checked += recipient.key
            assertTrue(!recipient.label.contains("fixture-account"))
            recipient.key == checked.first()
        }
        withContext(privacy) { backend.search("private fixture", 3, null) }
        key = "fixture-account-b"
        assertFailsWith<OutboundPrivacyDenied> { withContext(privacy) { backend.search("private fixture", 3, null) } }
        assertEquals(2, checked.distinct().size)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun redirectChecksDifferentOriginBeforeStartingSecondHttpCall() = runTest {
        // Numeric public addresses pass regular URL validation. The interceptor supplies all responses;
        // neither origin is contacted by this test.
        val contacted = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            contacted += request.url.host
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(302).message("Found").header("Location", "https://1.1.1.1/next?q=fixture")
                .body("".toResponseBody()).build()
        }.build()
        val checked = mutableListOf<String>()
        val privacy = OutboundPrivacy(setOf(LocalContentSource.DOCUMENT), "blocked") { recipient, _, _ ->
            assertTrue(recipient.requiresFreshConsent)
            checked += recipient.label
            recipient.label.endsWith("https://8.8.8.8")
        }
        val budget = SearchBudget()
        val denied = OutboundPrivacy(setOf(LocalContentSource.DOCUMENT), "blocked") { _, _, _ -> false }
        assertFailsWith<OutboundPrivacyDenied> { withContext(denied) {
            ReadUrlTool(budget, client = client).run("""{"url":"https://8.8.8.8/start"}""")
        } }
        assertEquals(0, budget.readsUsed)
        assertFailsWith<OutboundPrivacyDenied> { withContext(privacy) {
            ReadUrlTool(budget, client = client).run("""{"url":"https://8.8.8.8/start"}""")
        } }
        assertEquals(1, budget.readsUsed)
        assertEquals(listOf("read_url · https://8.8.8.8", "read_url · https://1.1.1.1"), checked)
        assertEquals(listOf("8.8.8.8"), contacted)
    }

    // ── web_search 工具 ─────────────────────────────────────────────────────

    @Test
    fun webSearchFormatsCitationsAndConsumesBudget() = runTest {
        val budget = SearchBudget()
        val tool = WebSearchTool(FakeBackend(listOf(SearchResult("T1", "https://a.com", "s1"), SearchResult("T2", "https://b.com", "s2"))), budget)
        val r = tool.run("""{"query":"test"}""")
        assertTrue(!r.isError)
        assertTrue(r.content.contains("[1] T1"))
        assertTrue(r.content.contains("[2] T2"))
        assertTrue(r.content.contains("https://a.com"))
        assertEquals(1, budget.searchesUsed)
    }

    @Test
    fun webSearchBudgetExhausted() = runTest {
        val budget = SearchBudget(maxSearches = 0)
        val tool = WebSearchTool(FakeBackend(listOf(SearchResult("T", "https://a.com", "s"))), budget)
        val r = tool.run("""{"query":"test"}""")
        assertTrue(r.isError)
        assertTrue(r.content.contains("预算用尽"))
    }

    @Test
    fun webSearchMissingQuery() = runTest {
        val tool = WebSearchTool(FakeBackend(emptyList()), SearchBudget())
        assertTrue(tool.run("{}").isError)
    }

    @Test
    fun webSearchBackendErrorFedBack() = runTest {
        val failing = object : SearchBackend {
            override val id = "fail"
            override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> = throw java.io.IOException("network down")
        }
        val tool = WebSearchTool(failing, SearchBudget())
        val r = tool.run("""{"query":"test"}""")
        assertTrue(r.isError)
        assertTrue(r.content.contains("搜索失败"))
    }

    // ── read_url 安全拒绝（SSRF/scheme/缺参）────────────────────────────────

    @Test
    fun readUrlRejectsSsrf() = runTest {
        val tool = ReadUrlTool(SearchBudget())
        val r = tool.run("""{"url":"http://127.0.0.1:${server.port}/"}""")
        assertTrue(r.isError)
        assertTrue(r.content.contains("SSRF") || r.content.contains("拒绝"))
    }

    @Test
    fun readUrlRejectsFileScheme() = runTest {
        val tool = ReadUrlTool(SearchBudget())
        val r = tool.run("""{"url":"file:///etc/passwd"}""")
        assertTrue(r.isError)
        assertTrue(r.content.contains("scheme") || r.content.contains("拒绝"))
    }

    @Test
    fun readUrlMissingUrl() = runTest {
        assertTrue(ReadUrlTool(SearchBudget()).run("{}").isError)
    }

    @Test
    fun readUrlBudgetExhausted() = runTest {
        val tool = ReadUrlTool(SearchBudget(maxReads = 0))
        // 公网 IP 通过安全校验后，预算耗尽 → 不发起请求
        val r = tool.run("""{"url":"http://93.184.216.34/"}""")
        assertTrue(r.isError)
        assertTrue(r.content.contains("预算用尽"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun readUrlAllowlistEnforced() = runTest {
        val tool = ReadUrlTool(SearchBudget(), allowlist = setOf("example.com"))
        // 公网 IP 不在 example.com 白名单 → 拒绝
        val r = tool.run("""{"url":"http://93.184.216.34/"}""")
        assertTrue(r.isError)
        assertTrue(r.content.contains("白名单"))
    }
}