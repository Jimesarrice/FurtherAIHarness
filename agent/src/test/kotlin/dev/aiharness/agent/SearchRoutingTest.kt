package dev.aiharness.agent

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 搜索链路：API 失败/空结果降级本地代理，工具结果标明实际来源。
 */
class SearchRoutingTest {

    private class ApiBackend(private val results: List<SearchResult>, private val error: Exception? = null) :
        SearchBackend {
        override val id = "deepseek"
        override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> {
            error?.let { throw it }
            return results
        }
    }

    private class LocalBackend(private val results: List<SearchResult>) : SearchBackend {
        override val id = "local-proxy"
        override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> = results
    }

    private val hit = SearchResult("标题", "https://example.com/a", "摘要")

    @Test
    fun `api success keeps api source`() = runTest {
        val backend = FallbackSearchBackend(ApiBackend(listOf(hit)), LocalBackend(emptyList()))
        val outcome = backend.searchWithOutcome("q")
        assertEquals("deepseek", outcome.backendId)
        assertEquals(null, outcome.note)
    }

    @Test
    fun `api failure falls back to local proxy with note`() = runTest {
        val backend = FallbackSearchBackend(
            ApiBackend(emptyList(), IllegalStateException("HTTP 401")),
            LocalBackend(listOf(hit)),
        )
        val outcome = backend.searchWithOutcome("q")
        assertEquals("local-proxy", outcome.backendId)
        assertTrue(outcome.note!!.contains("已降级本地代理"))
        assertEquals(1, outcome.results.size)
    }

    @Test
    fun `empty api result falls back too`() = runTest {
        val backend = FallbackSearchBackend(ApiBackend(emptyList()), LocalBackend(listOf(hit)))
        val outcome = backend.searchWithOutcome("q")
        assertEquals("local-proxy", outcome.backendId)
        assertTrue(outcome.note!!.contains("未返回结果"))
    }

    @Test
    fun `web search tool reports source and keeps budget`() = runTest {
        val budget = SearchBudget()
        val tool = WebSearchTool(
            FallbackSearchBackend(
                ApiBackend(emptyList(), RuntimeException("offline")),
                LocalBackend(listOf(hit)),
            ),
            budget,
        )
        val result = tool.run("""{"query":"测试"}""")
        assertTrue(result.content.startsWith("搜索来源：本地代理"))
        assertTrue(result.content.contains("[1] 标题"))
        assertTrue(result.content.contains("已降级本地代理"))
    }

    @Test
    fun `local proxy parses duck html`() {
        val html = """
            <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fone&rut=x">One</a>
            <a class="result__snippet">First snippet</a>
            <a class="result__a" href="https://example.com/two">Two</a>
            <a class="result__snippet">Second snippet</a>
        """.trimIndent()
        val results = LocalProxySearchBackend().parseDuckHtml(html, 5)
        assertEquals(listOf("https://example.com/one", "https://example.com/two"), results.map { it.url })
        assertEquals("First snippet", results[0].snippet)
        assertEquals("Two", results[1].title)
    }

    @Test
    fun `local proxy parses bing blocks`() {
        val html = """
            <li class="b_algo"><h2><a href="https://example.com/bing">Bing title</a></h2>
            <p>Bing snippet</p></li>
        """.trimIndent()
        val results = LocalProxySearchBackend().parseBing(html, 5)
        assertEquals(1, results.size)
        assertEquals("https://example.com/bing", results[0].url)
        assertEquals("Bing snippet", results[0].snippet)
    }

    @Test
    fun `headless page fetcher is preferred and truncated`() = runTest {
        val longText = "无头浏览器正文".repeat(400)
        val backend = LocalProxySearchBackend(pageTextFetcher = { longText })
        val excerpt = backend.pageExcerpt("https://example.com/article")
        assertEquals(1200, excerpt!!.length)
        assertTrue(excerpt.startsWith("无头浏览器正文"))
    }

    @Test
    fun `local proxy ignores non http links`() {
        val html = """<a class="result__a" href="javascript:alert(1)">bad</a>"""
        assertTrue(LocalProxySearchBackend().parseDuckHtml(html, 5).isEmpty())
    }
}
