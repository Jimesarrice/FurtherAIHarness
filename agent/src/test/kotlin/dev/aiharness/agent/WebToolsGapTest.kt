package dev.aiharness.agent

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 联网工具缺口补全：Brave/博查后端解析（MockWebServer 本地测试服务器，非生产代理）+ 结果去重 + SafeDns。
 */
class WebToolsGapTest {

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

    // ── Brave / 博查后端 ────────────────────────────────────────────────────

    @Test
    fun braveParsesResultsAndSendsToken() = runTest {
        server.enqueue(MockResponse().setBody("""{"web":{"results":[{"title":"T1","url":"https://a.com","description":"s1"}]}}"""))
        val backend = BraveBackend({ "brave-key" }, baseUrl = server.url("/").toString())
        val results = backend.search("q", 5, null)
        assertEquals(1, results.size)
        assertEquals("T1", results[0].title)
        assertEquals("https://a.com", results[0].url)
        assertEquals("s1", results[0].snippet)
        val recorded = server.takeRequest()
        assertEquals("brave-key", recorded.getHeader("X-Subscription-Token"))
        assertTrue(recorded.path!!.startsWith("/res/v1/web/search?q="))
    }

    @Test
    fun bochaParsesResultsAndSendsBearer() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":{"webPages":{"value":[{"name":"T1","url":"https://a.com","snippet":"s1"}]}}}"""))
        val backend = BochaBackend({ "bocha-key" }, baseUrl = server.url("/").toString())
        val results = backend.search("q", 5, null)
        assertEquals(1, results.size)
        assertEquals("T1", results[0].title)
        assertEquals("s1", results[0].snippet)
        val recorded = server.takeRequest()
        assertEquals("Bearer bocha-key", recorded.getHeader("Authorization"))
        assertEquals("/v1/web-search", recorded.path)
    }

    @Test
    fun braveHttpErrorThrows() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        val backend = BraveBackend({ "bad" }, baseUrl = server.url("/").toString())
        assertFailsWith<IOException> { backend.search("q", 5, null) }
    }

    // ── 结果去重（URL 归一化）──────────────────────────────────────────────

    @Test
    fun normalizeUrl() {
        assertEquals("https://example.com/path", SearchResultProcessor.normalizeUrl("HTTPS://Example.COM/path/"))
        assertEquals("https://example.com/path", SearchResultProcessor.normalizeUrl("https://example.com/path#frag"))
        assertEquals("https://example.com/path", SearchResultProcessor.normalizeUrl("https://example.com:443/path"))
        assertEquals("http://example.com/path", SearchResultProcessor.normalizeUrl("http://example.com:80/path"))
        assertEquals("https://example.com:8080/path", SearchResultProcessor.normalizeUrl("https://example.com:8080/path"))
        assertEquals("https://example.com/p?q=1", SearchResultProcessor.normalizeUrl("https://example.com/p?q=1"))
    }

    @Test
    fun dedupKeepsFirst() {
        val results = listOf(
            SearchResult("A", "https://example.com/p/", "s1"),
            SearchResult("B", "https://example.com/p", "s2"),   // 归一化后重复
            SearchResult("C", "https://example.com/p#x", "s3"), // 归一化后重复
            SearchResult("D", "https://other.com/p", "s4"),
        )
        val deduped = SearchResultProcessor.dedup(results)
        assertEquals(2, deduped.size)
        assertEquals("A", deduped[0].title)
        assertEquals("D", deduped[1].title)
    }

    // ── SafeDns（DNS rebinding 加固）───────────────────────────────────────

    @Test
    fun safeDnsRejectsLoopback() {
        assertFailsWith<IOException> { SafeDns.lookup("localhost") }
    }

    @Test
    fun safeDnsAllowsPublicLiteralIp() {
        // 字面公网 IP 无需 DNS，非内网 → 放行
        val addrs = SafeDns.lookup("93.184.216.34")
        assertTrue(addrs.isNotEmpty())
        assertEquals("93.184.216.34", addrs[0].hostAddress)
    }
}