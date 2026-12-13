package dev.aiharness.agent

import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import dev.aiharness.core.engine.fingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MinimalWebSearchBackendTest {
    private val bingHost = "www.bing.com"
    private val baiduHost = "www.baidu.com"
    private val query = "公开资料 A+B & C"

    @Test
    fun bingSuccessOnlyContactsBingAndReturnsOriginalLink() = runTest {
        val link = "https://example.org/guide?id=1&lang=zh"
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(link.encodeToByteArray())
        val requests = mutableListOf<Request>()
        val backend = backend(requests) {
            response(it, 200, """<li id='result' class='b_algo result'><h2><a href="https://www.bing.com/ck/a?u=a1$encoded&amp;x=1">公开 <b>指南</b></a></h2><p>必应摘要</p></li>""")
        }
        val outcome = backend.searchWithOutcome(query)
        assertEquals("bing", outcome.backendId)
        assertEquals(null, outcome.note)
        assertEquals(listOf(SearchResult("公开 指南", link, "必应摘要")), outcome.results)
        assertEquals(listOf(bingHost), requests.map { it.url.host })
        assertEquals("https", requests.single().url.scheme)
        assertEquals("/search", requests.single().url.encodedPath)
        assertEquals(query, requests.single().url.queryParameter("q"))
    }

    private fun redirect(request: Request, target: String) = response(request, 302).newBuilder()
        .header("Location", target).build()

    @Test fun regionalBingUsesOriginalQueryAndNeverContactsBaiduOnSuccess() = runTest {
        val requests = mutableListOf<Request>()
        val backend = backend(requests) {
            if (it.url.host == bingHost) redirect(it, "https://cn.bing.com/search?q=replaced&extra=unused")
            else response(it, 200, """<li class="b_algo" data-id iid=SERP.5330><h2><a target="_blank" href="https://example.org/">千问平台</a></h2></li>""")
        }
        val result = backend.searchWithOutcome(query)
        assertEquals("bing", result.backendId)
        assertEquals("千问平台", result.results.single().title)
        assertEquals(listOf(bingHost, "cn.bing.com"), requests.map { it.url.host })
        assertEquals(setOf("q"), requests.last().url.queryParameterNames)
        assertEquals(query, requests.last().url.queryParameter("q"))
    }

    @Test fun denialBeforeFirstSendCostsNoBudget() = runTest {
        val requests = mutableListOf<Request>()
        val toolBackend = backend(requests) { error("unexpected network") }
        val budget = SearchBudget()
        val privacy = OutboundPrivacy(setOf(LocalContentSource.DOCUMENT), "blocked") { _, _, _ -> false }
        assertFailsWith<OutboundPrivacyDenied> { withContext(privacy) {
            WebSearchTool(toolBackend, budget).run("""{"query":"$query"}""")
        } }
        assertEquals(0, budget.searchesUsed)
        assertTrue(requests.isEmpty())
    }

    @Test fun regionalBingRequiresItsOwnConsentAndDenialStopsTheSearch() = runTest {
        val requests = mutableListOf<Request>()
        val approvals = mutableListOf<String>()
        val privacy = OutboundPrivacy(setOf(LocalContentSource.DOCUMENT), "blocked") { recipient, key, _ ->
            approvals += recipient.label
            assertEquals(fingerprint(query), key)
            approvals.size == 1
        }
        val backend = backend(requests) { redirect(it, "https://cn.bing.com/search?q=fixture") }
        val budget = SearchBudget()
        val tool = WebSearchTool(backend, budget)
        assertFailsWith<OutboundPrivacyDenied> { withContext(privacy) { tool.run("""{"query":"$query"}""") } }
        assertEquals(1, budget.searchesUsed)
        assertEquals(listOf("bing · https://www.bing.com", "bing · https://cn.bing.com"), approvals)
        assertEquals(listOf(bingHost), requests.map { it.url.host })
    }

    @Test fun onlyOneRegionalHopIsAllowedAndOtherRedirectsFallBack() = runTest {
        for (target in listOf("https://cn.bing.com/search", "https://cn.bing.com/other", "https://example.org/search", "http://cn.bing.com/search")) {
            val requests = mutableListOf<Request>()
            val backend = backend(requests) {
                if (it.url.host == baiduHost) response(it, 200, BAIDU_HTML) else redirect(it, target)
            }
            assertEquals("baidu", backend.searchWithOutcome(query).backendId)
            val expected = if (target == "https://cn.bing.com/search") listOf(bingHost, "cn.bing.com", baiduHost)
                else listOf(bingHost, baiduHost)
            assertEquals(expected, requests.map { it.url.host })
        }
    }

    @Test fun baiduCanReadCardsBeyondFirstMiB() = runTest {
        val backend = backend(mutableListOf()) {
            if (it.url.host == bingHost) response(it, 503)
            else response(it, 200, " ".repeat(1_100_000) + BAIDU_HTML)
        }
        assertEquals("百度标题", backend.search(query).single().title)
    }

    @Test fun publicErrorsDistinguishTimeoutAndVerificationWithoutLeakingQueryOrSuggestingKeys() = runTest {
        val backend = backend(mutableListOf()) {
            if (it.url.host == bingHost) throw java.net.SocketTimeoutException(query)
            response(it, 200, "<title>百度安全验证</title>")
        }
        val result = WebSearchTool(backend, SearchBudget()).run("""{"query":"$query"}""")
        assertTrue(result.isError)
        assertTrue("必应：请求超时" in result.content && "百度：需要网页验证" in result.content)
        assertFalse("key" in result.content || query in result.content)
    }

    @Test
    fun bingHttpErrorTransportErrorOrEmptyPageFallsBackToBaidu() = runTest {
        val failures: List<(Request) -> Response> = listOf(
            { response(it, 503) },
            { response(it, 200, "<title>Challenge</title>") },
            { throw IOException("fixture timeout") },
        )
        for (fail in failures) {
            val requests = mutableListOf<Request>()
            val backend = backend(requests) { request ->
                if (request.url.host == bingHost) fail(request) else response(request, 200, BAIDU_HTML)
            }
            val budget = SearchBudget()
            val result = WebSearchTool(backend, budget).run("""{"query":"$query"}""")
            assertFalse(result.isError)
            assertTrue(result.content.startsWith("搜索来源：百度"))
            assertTrue(result.content.contains("已改用百度"))
            assertTrue(result.content.contains("[1] 百度标题\nhttps://www.baidu.com/link?url=fixture\n百度摘要"))
            assertEquals(1, budget.searchesUsed)
            assertEquals(listOf(bingHost, baiduHost), requests.map { it.url.host })
            assertEquals("https", requests.last().url.scheme)
            assertEquals("/s", requests.last().url.encodedPath)
            assertEquals(query, requests.last().url.queryParameter("wd"))
        }
    }

    @Test
    fun twoUnusablePagesReturnToolErrorWithoutThirdAttempt() = runTest {
        val requests = mutableListOf<Request>()
        val backend = backend(requests) { response(it, 429) }
        val result = WebSearchTool(backend, SearchBudget()).run("""{"query":"$query"}""")
        assertTrue(result.isError)
        assertTrue(result.content.contains("必应和百度均未返回可用结果"))
        assertEquals(listOf(bingHost, baiduHost), requests.map { it.url.host })
    }

    @Test
    fun denyingBingStopsBeforeNetworkAndDenyingBaiduStopsBeforeResending() = runTest {
        for (approveBing in listOf(false, true)) {
            val requests = mutableListOf<Request>()
            val checked = mutableListOf<Pair<String, String>>()
            val sources = setOf(LocalContentSource.DOCUMENT)
            val privacy = OutboundPrivacy(sources, "blocked") { recipient, requestKey, actualSources ->
                assertEquals(sources, actualSources)
                assertEquals(fingerprint(query), requestKey)
                checked += recipient.label to recipient.key
                approveBing && recipient.label.startsWith("bing · ")
            }
            val backend = backend(requests) { response(it, 200, "<title>No results</title>") }
            assertFailsWith<OutboundPrivacyDenied> {
                withContext(privacy) { WebSearchTool(backend, SearchBudget()).run("""{"query":"$query"}""") }
            }
            val labels = listOf("bing · https://$bingHost", "baidu · https://$baiduHost")
            assertEquals(labels.take(if (approveBing) 2 else 1), checked.map { it.first })
            assertEquals(checked.size, checked.map { it.second }.distinct().size)
            assertEquals(if (approveBing) listOf(bingHost) else emptyList(), requests.map { it.url.host })
        }
    }

    @Test
    fun cancellationStopsBeforeTryingBaidu() = runTest {
        val requests = mutableListOf<Request>()
        val checked = mutableListOf<String>()
        val privacy = OutboundPrivacy(setOf(LocalContentSource.DOCUMENT), "blocked") { recipient, _, _ ->
            checked += recipient.label
            throw CancellationException("fixture")
        }
        val backend = backend(requests) { response(it, 200, BAIDU_HTML) }
        assertFailsWith<CancellationException> { withContext(privacy) { backend.search(query) } }
        assertEquals(listOf("bing · https://$bingHost"), checked)
        assertTrue(requests.isEmpty())
    }

    private fun backend(requests: MutableList<Request>, respond: (Request) -> Response): MinimalWebSearchBackend =
        MinimalWebSearchBackend(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            respond(request)
        }.build())

    private fun response(request: Request, code: Int, html: String = ""): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
        .body(html.toResponseBody()).build()

    private companion object {
        const val BAIDU_HTML = """
            <div id="1" class="result c-container">
                <h3 class="t"><a href="/link?url=fixture">百度标题</a></h3>
                <div class="c-abstract"><em>百度</em>摘要</div>
            </div>
        """
    }
}
