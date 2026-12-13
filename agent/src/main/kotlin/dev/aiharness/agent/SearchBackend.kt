package dev.aiharness.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import dev.aiharness.core.engine.OutboundRecipient
import dev.aiharness.core.engine.fingerprint
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 统一搜索后端（计划书 §4.6、08 分册 §1/§2，R14，「同名工具多后端」模型无感知）。
 *
 * **URL 纪律**：各后端用真实官方端点（api.tavily.com / 用户自建 SearXNG / html.duckduckgo.com），
 * 严禁代理替换；供应商可达性由用户网络决定，失败给明确错误（08 分册 §2「App 不做代理」）。
 */

/** 统一搜索结果（08 分册 §1：title/url/snippet + 可选 published_date）。 */
data class SearchResult(
    val title: String,
    val url: String,
    val snippet: String,
    val publishedDate: String? = null,
)

interface SearchBackend {
    val id: String
    suspend fun search(query: String, maxResults: Int = 5, timeRange: String? = null): List<SearchResult>

    /** 默认实现只报告自身；组合/降级后端覆盖它以返回实际来源。 */
    suspend fun searchWithOutcome(
        query: String,
        maxResults: Int = 5,
        timeRange: String? = null,
    ): SearchOutcome = SearchOutcome(search(query, maxResults, timeRange), id)
}

/** 一次搜索实际走的后端与降级说明（供工具结果告诉模型“来源”）。 */
data class SearchOutcome(
    val results: List<SearchResult>,
    val backendId: String,
    val note: String? = null,
)

/** 先试主后端，失败或空结果时降级备用后端；降级原因随结果返回。 */
class FallbackSearchBackend(
    private val primary: SearchBackend,
    private val fallback: SearchBackend,
) : SearchBackend {
    override val id: String get() = "${primary.id}->${fallback.id}"

    override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> =
        searchWithOutcome(query, maxResults, timeRange).results

    override suspend fun searchWithOutcome(
        query: String,
        maxResults: Int,
        timeRange: String?,
    ): SearchOutcome {
        var note: String? = null
        try {
            val results = primary.search(query, maxResults, timeRange)
            if (results.isNotEmpty()) return SearchOutcome(results, primary.id)
            note = "${primary.id} 未返回结果"
        } catch (e: OutboundPrivacyDenied) { throw e }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            note = "${primary.id} 不可用：${e.message ?: e.javaClass.simpleName}"
        }
        val results = fallback.search(query, maxResults, timeRange)
        return SearchOutcome(results, fallback.id, "$note；已降级本地代理")
    }
}

internal val SEARCH_JSON = Json { ignoreUnknownKeys = true; isLenient = true }
internal val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

internal fun searchClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15_000, TimeUnit.MILLISECONDS)
    .readTimeout(30_000, TimeUnit.MILLISECONDS)
    .build()

internal fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

/** No silent HTTP retry or redirect on a request carrying tagged data. */
internal fun OkHttpClient.noImplicitResend(): OkHttpClient = newBuilder()
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()

internal suspend fun OkHttpClient.searchRequest(
    request: Request, service: String, endpoint: String, query: String, account: String = "",
): okhttp3.Response {
    if (OutboundPrivacy.active()?.sources.isNullOrEmpty()) return newCall(request).execute()
    OutboundPrivacy.check(OutboundRecipient.endpoint(service, endpoint, account), fingerprint(query))
    return noImplicitResend().newCall(request).execute()
}

/** Tavily（默认推荐，需 key）：POST {baseUrl}/search，默认真实官方端点 https://api.tavily.com。 */
class TavilyBackend(
    private val apiKeyProvider: () -> String?,
    private val client: OkHttpClient = searchClient(),
    private val baseUrl: String = "https://api.tavily.com",
) : SearchBackend {
    override val id = "tavily"
    override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> = withContext(Dispatchers.IO) {
        val key = apiKeyProvider().orEmpty()
        val payload = buildJsonObject {
            put("api_key", key)
            put("query", query)
            put("max_results", maxResults)
            put("search_depth", "basic")
            if (timeRange != null) put("time_range", timeRange)
        }
        val req = Request.Builder().url(baseUrl.trimEnd('/') + "/search")
            .post(payload.toString().toRequestBody(JSON_MEDIA)).build()
        client.searchRequest(req, id, baseUrl, query, key).use { resp ->
            if (!resp.isSuccessful) throw IOException("Tavily HTTP ${resp.code}（检查 key/网络）")
            val root = SEARCH_JSON.parseToJsonElement(resp.body!!.string()).jsonObject
            root["results"]?.jsonArray?.map { el ->
                val o = el.jsonObject
                SearchResult(
                    title = o["title"]?.jsonPrimitive?.content ?: "",
                    url = o["url"]?.jsonPrimitive?.content ?: "",
                    snippet = o["content"]?.jsonPrimitive?.content ?: "",
                    publishedDate = o["published_date"]?.jsonPrimitive?.content,
                )
            } ?: emptyList()
        }
    }
}

/** SearXNG（自建免 key）：GET {instance}/search?q=&format=json。instance 为用户自建真实实例。 */
class SearXNGBackend(
    private val instanceUrl: String,
    private val client: OkHttpClient = searchClient(),
) : SearchBackend {
    override val id = "searxng"
    override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> = withContext(Dispatchers.IO) {
        val url = instanceUrl.trimEnd('/') + "/search?q=" + enc(query) + "&format=json"
        val req = Request.Builder().url(url).get().build()
        client.searchRequest(req, id, instanceUrl, query).use { resp ->
            if (!resp.isSuccessful) throw IOException("SearXNG HTTP ${resp.code}（检查实例可达）")
            val root = SEARCH_JSON.parseToJsonElement(resp.body!!.string()).jsonObject
            root["results"]?.jsonArray?.take(maxResults)?.map { el ->
                val o = el.jsonObject
                SearchResult(
                    title = o["title"]?.jsonPrimitive?.content ?: "",
                    url = o["url"]?.jsonPrimitive?.content ?: "",
                    snippet = o["content"]?.jsonPrimitive?.content ?: "",
                    publishedDate = o["publishedDate"]?.jsonPrimitive?.content,
                )
            } ?: emptyList()
        }
    }
}

/** DuckDuckGo（零配置兜底，HTML 解析，无官方 API；实测可能反爬 202，失败给明确错误）。默认真实端点。 */
class DuckDuckGoBackend(
    private val client: OkHttpClient = searchClient(),
    private val baseUrl: String = "https://html.duckduckgo.com",
) : SearchBackend {
    override val id = "duckduckgo"
    override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> = withContext(Dispatchers.IO) {
        val url = baseUrl.trimEnd('/') + "/html/?q=" + enc(query)
        val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (compatible; AIHarness/1.0)").get().build()
        client.searchRequest(req, id, baseUrl, query).use { resp ->
            if (!resp.isSuccessful) throw IOException("DuckDuckGo HTTP ${resp.code}（可能反爬限流，建议换 Tavily/SearXNG）")
            parseHtml(resp.body!!.string(), maxResults)
        }
    }

    /** 解析 result__a（href 含 uddg=真实URL）+ result__snippet。 */
    internal fun parseHtml(html: String, maxResults: Int): List<SearchResult> {
        val linkRe = Regex("""<a[^>]*class="result__a"[^>]*href="([^"]*)"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        val snippetRe = Regex("""<a[^>]*class="result__snippet"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        val snippets = snippetRe.findAll(html).map { stripTags(it.groupValues[1]).trim() }.toList()
        return linkRe.findAll(html).take(maxResults).mapIndexed { i, m ->
            val href = m.groupValues[1]
            val realUrl = extractUddg(href)
            SearchResult(title = stripTags(m.groupValues[2]).trim(), url = realUrl, snippet = snippets.getOrElse(i) { "" })
        }.toList()
    }

    private fun extractUddg(href: String): String {
        val idx = href.indexOf("uddg=")
        if (idx < 0) return href
        val raw = href.substring(idx + 5).substringBefore("&")
        return try { java.net.URLDecoder.decode(raw, "UTF-8") } catch (_: Exception) { raw }
    }

    private fun stripTags(s: String): String = s.replace(Regex("<[^>]*>"), "").replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'").replace("&lt;", "<").replace("&gt;", ">")
}

/** Brave Search（需 key）：GET {base}/res/v1/web/search?q=，头 X-Subscription-Token。默认真实官方端点。 */
class BraveBackend(
    private val apiKeyProvider: () -> String?,
    private val client: OkHttpClient = searchClient(),
    private val baseUrl: String = "https://api.search.brave.com",
) : SearchBackend {
    override val id = "brave"
    override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> = withContext(Dispatchers.IO) {
        val url = baseUrl.trimEnd('/') + "/res/v1/web/search?q=" + enc(query) + "&count=" + maxResults
        val req = Request.Builder().url(url)
            .header("X-Subscription-Token", apiKeyProvider() ?: "")
            .header("Accept", "application/json")
            .get().build()
        client.searchRequest(req, id, baseUrl, query, req.header("X-Subscription-Token").orEmpty()).use { resp ->
            if (!resp.isSuccessful) throw IOException("Brave HTTP ${resp.code}（检查 key/网络）")
            val root = SEARCH_JSON.parseToJsonElement(resp.body!!.string()).jsonObject
            root["web"]?.jsonObject?.get("results")?.jsonArray?.map { el ->
                val o = el.jsonObject
                SearchResult(
                    title = o["title"]?.jsonPrimitive?.contentOrNull ?: "",
                    url = o["url"]?.jsonPrimitive?.contentOrNull ?: "",
                    snippet = o["description"]?.jsonPrimitive?.contentOrNull ?: "",
                )
            } ?: emptyList()
        }
    }
}

/** 博查 Bocha（需 key，国内直连中文好）：POST {base}/v1/web-search，Bearer。默认真实官方端点。 */
class BochaBackend(
    private val apiKeyProvider: () -> String?,
    private val client: OkHttpClient = searchClient(),
    private val baseUrl: String = "https://api.bochaai.com",
) : SearchBackend {
    override val id = "bocha"
    override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("query", query)
            put("count", maxResults)
            if (timeRange != null) put("freshness", timeRange)
        }
        val req = Request.Builder().url(baseUrl.trimEnd('/') + "/v1/web-search")
            .header("Authorization", "Bearer ${apiKeyProvider() ?: ""}")
            .post(payload.toString().toRequestBody(JSON_MEDIA)).build()
        client.searchRequest(req, id, baseUrl, query, req.header("Authorization").orEmpty()).use { resp ->
            if (!resp.isSuccessful) throw IOException("博查 HTTP ${resp.code}（检查 key/网络）")
            val root = SEARCH_JSON.parseToJsonElement(resp.body!!.string()).jsonObject
            root["data"]?.jsonObject?.get("webPages")?.jsonObject?.get("value")?.jsonArray?.map { el ->
                val o = el.jsonObject
                SearchResult(
                    title = o["name"]?.jsonPrimitive?.contentOrNull ?: "",
                    url = o["url"]?.jsonPrimitive?.contentOrNull ?: "",
                    snippet = o["snippet"]?.jsonPrimitive?.contentOrNull ?: "",
                )
            } ?: emptyList()
        }
    }
}

/**
 * 搜索结果处理（08 分册 §4）：URL 归一化去重（保序留首见）。
 * 归一化：scheme/host 小写、去默认端口、去尾斜杠、去 fragment；query 保留（不同 query 视为不同页）。
 */
object SearchResultProcessor {
    fun normalizeUrl(url: String): String {
        val noFragment = url.substringBefore('#')
        return try {
            val u = java.net.URI(noFragment)
            val scheme = (u.scheme ?: "https").lowercase()
            val host = (u.host ?: "").lowercase()
            val port = if (u.port > 0 && !((scheme == "http" && u.port == 80) || (scheme == "https" && u.port == 443))) ":${u.port}" else ""
            val path = (u.rawPath ?: "").trimEnd('/')
            val query = if (u.rawQuery != null) "?${u.rawQuery}" else ""
            "$scheme://$host$port$path$query"
        } catch (_: Exception) {
            noFragment.lowercase().trimEnd('/')
        }
    }

    fun dedup(results: List<SearchResult>): List<SearchResult> {
        val seen = HashSet<String>()
        return results.filter { seen.add(normalizeUrl(it.url)) }
    }
}

/**
 * 本地搜索代理（参考 ollama-web）：不依赖搜索 API key，抓取公开搜索页并读取前几条正文。
 *
 * 先试 DuckDuckGo HTML/Lite，再试 Bing；结果 URL 必须通过 [UrlSafety] 与 [SafeDns]，
 * 正文截断后放进 snippet，让短上下文模型也能直接拿到可引用内容。
 */
class LocalProxySearchBackend(
    private val client: OkHttpClient = searchClient().newBuilder().dns(SafeDns).build(),
    private val pageLimit: Int = 3,
    private val pageChars: Int = 1200,
    /** 宿主提供的无头页面读取（如 Android WebView）；返回 null 时回退 HTTP 抽取。 */
    private val pageTextFetcher: (suspend (String) -> String?)? = null,
) : SearchBackend {

    override val id = "local-proxy"

    override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> =
        withContext(Dispatchers.IO) {
            val results = searchEngines(query, maxResults)
            // Excerpts can launch a WebView or follow redirects; never do that with a tagged query.
            if (!OutboundPrivacy.active()?.sources.isNullOrEmpty()) return@withContext results.take(maxResults)
            results.mapIndexed { index, result ->
                if (index >= pageLimit || result.url.isBlank()) {
                    result
                } else {
                    val excerpt = pageExcerpt(result.url)
                    if (excerpt.isNullOrBlank()) result else result.copy(
                        snippet = listOf(result.snippet, "正文摘录：$excerpt")
                            .filter { it.isNotBlank() }
                            .joinToString("\n"),
                    )
                }
            }
        }

    private suspend fun searchEngines(query: String, maxResults: Int): List<SearchResult> {
        val attempts = listOf<Pair<String, (String, Int) -> List<SearchResult>>>(
            "https://html.duckduckgo.com/html/?q=" to ::parseDuckHtml,
            "https://lite.duckduckgo.com/lite/?q=" to ::parseDuckLite,
            "https://www.bing.com/search?q=" to ::parseBing,
        )
        for ((base, parser) in attempts) {
            val results = try {
                fetchSearchPage(base + enc(query), parser, maxResults, base.substringBefore('?'), query)
            } catch (denied: OutboundPrivacyDenied) { throw denied }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            if (!results.isNullOrEmpty()) return results
        }
        return emptyList()
    }

    private suspend fun fetchSearchPage(
        url: String,
        parser: (String, Int) -> List<SearchResult>,
        maxResults: Int,
        endpoint: String,
        query: String,
    ): List<SearchResult> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_UA)
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .get()
            .build()
        client.searchRequest(req, id, endpoint, query).use { resp ->
            if (!resp.isSuccessful) throw IOException("搜索页 HTTP ${resp.code}")
            val html = resp.body?.string().orEmpty()
            if (html.isBlank()) throw IOException("搜索页为空")
            return parser(html, maxResults)
        }
    }

    internal fun parseDuckHtml(html: String, maxResults: Int): List<SearchResult> {
        val linkRe = Regex("""<a[^>]*class="result__a"[^>]*href="([^"]*)"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        val snippetRe = Regex("""<a[^>]*class="result__snippet"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        val snippets = snippetRe.findAll(html).map { clean(it.groupValues[1]) }.toList()
        return linkRe.findAll(html).take(maxResults).mapIndexedNotNull { index, match ->
            val url = extractUddg(match.groupValues[1])
            if (!url.startsWith("http")) return@mapIndexedNotNull null
            SearchResult(clean(match.groupValues[2]), url, snippets.getOrElse(index) { "" })
        }.toList()
    }

    internal fun parseDuckLite(html: String, maxResults: Int): List<SearchResult> {
        val linkRe = Regex(
            """<a[^>]*class=['"]result-link['"][^>]*href=['"]([^'"]+)['"][^>]*>(.*?)</a>""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val snippetRe = Regex(
            """<td[^>]*class=['"]result-snippet['"][^>]*>(.*?)</td>""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val snippets = snippetRe.findAll(html).map { clean(it.groupValues[1]) }.toList()
        return linkRe.findAll(html).take(maxResults).mapIndexedNotNull { index, match ->
            val url = extractUddg(match.groupValues[1])
            if (!url.startsWith("http")) return@mapIndexedNotNull null
            SearchResult(clean(match.groupValues[2]), url, snippets.getOrElse(index) { "" })
        }.toList()
    }

    internal fun parseBing(html: String, maxResults: Int): List<SearchResult> {
        val blockRe = Regex(
            """<li class="b_algo"[^>]*>(.*?)</li>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val linkRe = Regex("""<a[^>]*href="([^"]+)"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        val snippetRe = Regex("""<p[^>]*>(.*?)</p>""", RegexOption.DOT_MATCHES_ALL)
        return blockRe.findAll(html).take(maxResults).mapNotNull { block ->
            val body = block.groupValues[1]
            val link = linkRe.find(body) ?: return@mapNotNull null
            val url = clean(link.groupValues[1])
            if (!url.startsWith("http")) return@mapNotNull null
            SearchResult(
                title = clean(link.groupValues[2]),
                url = url,
                snippet = snippetRe.find(body)?.let { clean(it.groupValues[1]) }.orEmpty(),
            )
        }.toList()
    }

    internal suspend fun pageExcerpt(url: String): String? {
        when (val verdict = UrlSafety.check(url, emptySet())) {
            is UrlSafety.Verdict.Rejected -> return null
            is UrlSafety.Verdict.Allowed -> Unit
        }
        pageTextFetcher?.let { fetcher ->
            val text = runCatching { fetcher(url) }.getOrNull()
            if (!text.isNullOrBlank() && text.length >= 80) return text.take(pageChars)
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_UA)
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .get()
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val type = resp.header("Content-Type").orEmpty().lowercase()
                if (type.isNotBlank() && "html" !in type && "text/" !in type) return@use null
                val html = resp.body?.string().orEmpty().take(300_000)
                HtmlExtractor.toText(html).take(pageChars)
            }
        }.getOrNull()
    }

    private fun extractUddg(href: String): String {
        val idx = href.indexOf("uddg=")
        if (idx < 0) return href
        val raw = href.substring(idx + 5).substringBefore("&")
        return try { java.net.URLDecoder.decode(raw, "UTF-8") } catch (_: Exception) { raw }
    }

    private fun clean(value: String): String = HtmlExtractor.toText(value).trim()

    private companion object {
        const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}

/**
 * SafeDns（DNS rebinding 加固，08 分册 §3 SSRF 防护）：解析后对每个 IP 重查 SSRF，
 * 拒绝环回/私网/链路本地，防域名解析到内网。解析失败或含内网 IP → 抛 IOException（fail-closed）。
 * 供 read_url 的 OkHttpClient 使用（.dns(SafeDns)）。
 */
object SafeDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addrs = Dns.SYSTEM.lookup(hostname)
        for (addr in addrs) {
            if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isAnyLocalAddress) {
                throw IOException("SSRF 防护：$hostname 解析到内网/环回地址 ${addr.hostAddress}")
            }
        }
        return addrs
    }
}