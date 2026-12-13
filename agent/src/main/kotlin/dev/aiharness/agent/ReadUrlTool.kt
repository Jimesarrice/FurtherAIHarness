package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import dev.aiharness.core.engine.OutboundRecipient
import dev.aiharness.core.engine.fingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * read_url 内置工具（计划书 §4.6、08 分册 §3，R14，PocketPal 双层防线）。
 *
 * 流程：解析 url → **UrlSafety 校验**（scheme 白名单 + SSRF 防护 + 域名白名单）→ 预算守卫（≤8 次）
 * → OkHttp 拉 HTML（200KB 上限）→ HtmlExtractor 抽正文 → 注入 token 预算 → **UntrustedContent nonce 包裹**。
 *
 * **URL 纪律**：只读真实目标 URL（用户点名 / search 命中），经 UrlSafety 校验，**禁代理替换**；
 * 白名单只信结构化来源，绝不解析模型 summary。只读但消费预算 → 非并发安全。
 */
class ReadUrlTool(
    private val budget: SearchBudget,
    private val allowlist: Set<String> = emptySet(),
    /** 默认客户端带 SafeDns（解析后重查 SSRF，防 DNS rebinding）。 */
    private val client: OkHttpClient = searchClient().newBuilder().dns(SafeDns).build(),
) {
    val definition: ToolDefinition = ToolDefinition(
        schema = ToolSchema(
            name = "read_url",
            description = "读取一个网页的正文（Markdown），用于精读搜索结果或用户给出的链接。",
            parametersJson = """{"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}""",
        ),
        isReadOnly = true,
        isConcurrencySafe = false,
        executor = ToolExecutor { args -> run(args) },
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun run(argumentsJson: String): ToolResult {
        val url = try {
            json.parseToJsonElement(argumentsJson).jsonObject["url"]?.jsonPrimitive?.content
        } catch (_: Exception) {
            null
        } ?: return ToolResult("读取失败：缺少 url 参数", isError = true)

        // URL 安全校验（scheme + SSRF + 白名单），拒绝即回喂错误
        when (val v = UrlSafety.check(url, allowlist)) {
            is UrlSafety.Verdict.Rejected -> return ToolResult("URL 被拒绝：${v.reason}", isError = true)
            is UrlSafety.Verdict.Allowed -> Unit
        }

        val privacy = dev.aiharness.core.engine.OutboundPrivacy.active()
        val before = privacy?.approvedRequests
        if (!budget.tryConsumeRead()) return ToolResult(budget.exhaustedMessage(), isError = true)
        return try {
            val (html, finalUrl) = fetch(url)
            val title = HtmlExtractor.extractTitle(html) ?: finalUrl
            val text = HtmlExtractor.toText(html)
            val content = "# $title\n\n$text"
            if (!budget.tryConsumeTokens(content)) return ToolResult(budget.exhaustedMessage(), isError = true)
            ToolResult(UntrustedContent.wrap(content, source = finalUrl))
        } catch (e: CancellationException) { throw e }
        catch (e: OutboundPrivacyDenied) {
            if (privacy != null && privacy.approvedRequests == before) budget.refundUnsentRead()
            throw e
        }
        catch (e: Exception) {
            ToolResult("读取失败：${e.message ?: e.toString()}", isError = true)
        }
    }

    /** 拉取 HTML，200KB 上限（超限截断 + 标注，08 分册 §3）。仅真实目标 URL，无代理。 */
    private suspend fun fetch(url: String): Pair<String, String> = withContext(Dispatchers.IO) {
        val transport = client.noImplicitResend()
        var target = url
        repeat(6) {
            val req = Request.Builder().url(target)
                .header("User-Agent", "Mozilla/5.0 (compatible; AIHarness/1.0)")
                .get().build()
            val recipient = OutboundRecipient.endpoint("read_url", req.url.toString(), originOnly = true, requiresFreshConsent = true)
            OutboundPrivacy.check(recipient, fingerprint(target))
            transport.newCall(req).execute().use { resp ->
                if (resp.code in setOf(301, 302, 303, 307, 308)) {
                    val next = resp.header("Location")?.let(req.url::resolve)?.toString()
                        ?: throw IOException("无效的重定向")
                    when (val verdict = UrlSafety.check(next, allowlist)) {
                        is UrlSafety.Verdict.Rejected -> throw IOException("重定向被拒绝：${verdict.reason}")
                        is UrlSafety.Verdict.Allowed -> Unit
                    }
                    target = next
                } else {
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val source = resp.body?.source() ?: throw IOException("空响应体")
                    source.request(MAX_BYTES + 1)
                    val html = if (source.buffer.size > MAX_BYTES) {
                        source.buffer.readString(MAX_BYTES, Charsets.UTF_8) + "\n[内容超 200KB 已截断]"
                    } else {
                        source.buffer.readString(Charsets.UTF_8)
                    }
                    return@withContext html to req.url.toString()
                }
            }
        }
        throw IOException("重定向次数过多")
    }

    companion object {
        const val MAX_BYTES: Long = 200L * 1024
    }
}