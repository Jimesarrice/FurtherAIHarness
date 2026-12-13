package dev.aiharness.agent

import dev.aiharness.core.engine.OutboundPrivacyDenied
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import java.util.Base64
import java.util.concurrent.TimeUnit

internal class PublicSearchFailure(bing: String, baidu: String) :
    IOException("必应和百度均未返回可用结果（必应：$bing；百度：$baidu）")

/** Public search pages used by Minimal chat. A fallback sends a new request to a different recipient. */
class MinimalWebSearchBackend(
    client: OkHttpClient = searchClient().newBuilder().dns(SafeDns).callTimeout(12, TimeUnit.SECONDS).build(),
) : SearchBackend {
    override val id = "bing->baidu"
    private val transport = client.noImplicitResend()

    override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> =
        searchWithOutcome(query, maxResults, timeRange).results

    override suspend fun searchWithOutcome(query: String, maxResults: Int, timeRange: String?): SearchOutcome =
        withContext(Dispatchers.IO) {
            val bing = attempt(BING, query, maxResults)
            if (bing.results.isNotEmpty()) return@withContext SearchOutcome(bing.results, BING.id)
            ensureActive()
            val baidu = attempt(BAIDU, query, maxResults)
            if (baidu.results.isEmpty()) throw PublicSearchFailure(bing.reason, baidu.reason)
            SearchOutcome(baidu.results, BAIDU.id, "必应：${bing.reason}，已改用百度")
        }

    private data class Attempt(val results: List<SearchResult> = emptyList(), val reason: String = "")

    private suspend fun attempt(page: SearchPage, query: String, maxResults: Int): Attempt = try {
        val initial = fetch(page, page.endpoint, query, maxResults)
        if (initial != null) initial else {
            // Only Bing's public regional search endpoint is eligible for one extra hop.
            // Rebuild from the original query and authorize the new recipient separately.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            checkNotNull(fetch(page, CN_BING, query, maxResults))
        }
    } catch (denied: OutboundPrivacyDenied) {
        throw denied
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: IOException) {
        Attempt(reason = when (e) {
            is UnknownHostException -> "域名解析失败"
            is InterruptedIOException -> "请求超时"
            is SSLException -> "HTTPS 连接失败"
            is ConnectException -> "无法建立连接"
            else -> "网络请求失败"
        })
    }

    /** Null means a verified www.bing.com → cn.bing.com search redirect, never an arbitrary URL. */
    private suspend fun fetch(page: SearchPage, endpoint: HttpUrl, query: String, maxResults: Int): Attempt? {
        val url = endpoint.newBuilder().addQueryParameter(page.queryParameter, query).build()
        val request = Request.Builder().url(url)
            .header("User-Agent", BROWSER_UA)
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .build()
        return transport.searchRequest(request, page.id, endpoint.toString(), query).use { response ->
            if (response.isRedirect) {
                val target = response.header("Location")?.let(url::resolve)
                if (endpoint == BING.endpoint && target?.newBuilder()?.query(null)?.fragment(null)?.build() == CN_BING) {
                    return@use null
                }
                return@use Attempt(reason = "HTTP ${response.code}，未跟随非预期跳转")
            }
            if (!response.isSuccessful) return@use Attempt(reason = "HTTP ${response.code}")
            // Baidu's inline scripts and styles can push the result cards past the first MiB.
            val limit = if (page == BAIDU) 2 * MAX_HTML_BYTES else MAX_HTML_BYTES
            val sample = response.peekBody(limit)
            val truncated = sample.contentLength() == limit
            val html = sample.string()
            val results = parseResults(html, page, maxResults)
            val reason = when {
                results.isNotEmpty() -> ""
                html.isBlank() -> "响应为空"
                HtmlExtractor.extractTitle(html)?.contains("安全验证") == true ||
                    html.contains("id=\"b_captcha\"", ignoreCase = true) -> "需要网页验证"
                truncated -> "页面过大，截取部分未找到结果"
                else -> "页面中未识别到搜索结果"
            }
            Attempt(results, reason)
        }
    }

    private fun parseResults(html: String, page: SearchPage, maxResults: Int): List<SearchResult> {
        val starts = page.resultStart.findAll(html).map { it.range.first }.toList()
        val results = starts.asSequence().mapIndexedNotNull { index, start ->
            val end = starts.getOrElse(index + 1) { html.length }
            val block = html.substring(start, end)
            val heading = page.heading.find(block) ?: return@mapIndexedNotNull null
            val link = LINK.find(heading.groupValues[1]) ?: return@mapIndexedNotNull null
            val title = HtmlExtractor.toText(link.groupValues[3])
            val href = HtmlExtractor.toText(link.groupValues[2])
            val url = if (page == BING) bingResultUrl(href) else baiduResultUrl(href)
            if (url == null || title.isBlank()) return@mapIndexedNotNull null
            val body = block.substring(heading.range.last + 1)
            val snippet = page.snippet.find(body)?.groupValues?.get(1)?.let(HtmlExtractor::toText).orEmpty()
            SearchResult(title, url.toString(), snippet)
        }
        return results.distinctBy { SearchResultProcessor.normalizeUrl(it.url) }.take(maxResults).toList()
    }

    private fun bingResultUrl(href: String): HttpUrl? {
        val url = href.toHttpUrlOrNull() ?: BING.endpoint.resolve(href.takeIf { it.startsWith("//") } ?: return null)
        if (url == null || !UrlSafety.matchesAllowlist(url.host, setOf("bing.com")) || url.encodedPath != "/ck/a") return url
        val encoded = url.queryParameter("u")?.takeIf { it.startsWith("a1") } ?: return null
        return try {
            Base64.getUrlDecoder().decode(encoded.substring(2)).toString(Charsets.UTF_8).toHttpUrlOrNull()
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun baiduResultUrl(href: String): HttpUrl? = href.toHttpUrlOrNull() ?: when {
        href.startsWith("//") || href.startsWith("/link?") -> BAIDU.endpoint.resolve(href)
        else -> null
    }

    private data class SearchPage(
        val id: String,
        val endpoint: HttpUrl,
        val queryParameter: String,
        val resultStart: Regex,
        val heading: Regex,
        val snippet: Regex,
    )

    private companion object {
        const val MAX_HTML_BYTES = 1_048_576L
        const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        val LINK = htmlPattern("""<a\b[^>]*\bhref\s*=\s*(['"])(.*?)\1[^>]*>(.*?)</a>""")
        val CN_BING = checkNotNull("https://cn.bing.com/search".toHttpUrlOrNull())
        val BING = SearchPage(
            "bing", checkNotNull("https://www.bing.com/search".toHttpUrlOrNull()), "q",
            htmlPattern("""<li\b[^>]*\bclass\s*=\s*['"](?:[^'"]*\s)?b_algo(?=\s|['"])[^'"]*['"][^>]*>"""),
            htmlPattern("""<h2\b[^>]*>(.*?)</h2>"""),
            htmlPattern("""<p\b[^>]*>(.*?)</p>"""),
        )
        val BAIDU = SearchPage(
            "baidu", checkNotNull("https://www.baidu.com/s".toHttpUrlOrNull()), "wd",
            htmlPattern("""<div\b[^>]*\bclass\s*=\s*['"](?:[^'"]*\s)?result(?:-op)?(?=\s|['"])[^'"]*['"][^>]*>"""),
            htmlPattern("""<h3\b[^>]*>(.*?)</h3>"""),
            htmlPattern("""<(?:div|span|p)\b[^>]*\bclass\s*=\s*['"][^'"]*(?:c-abstract|content-right|c-span-last|c-color-text)[^'"]*['"][^>]*>(.*?)</(?:div|span|p)>"""),
        )

        fun htmlPattern(pattern: String) = Regex(pattern, setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    }
}
