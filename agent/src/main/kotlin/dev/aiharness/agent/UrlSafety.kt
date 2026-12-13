package dev.aiharness.agent

import java.net.InetAddress
import java.net.URI

/**
 * URL 安全（计划书 §4.6、08 分册 §3，PocketPal 双层防线，R14）。
 *
 * **URL 纪律的代码落点**：仅放行与任务目标一致的真实 URL，禁代理替换；白名单只信结构化来源
 * （用户点名 host / search 命中 / read_url links），绝不解析模型 summary 决定白名单。
 *
 * 三道防线：
 * 1. **scheme 白名单**：仅 http/https，禁 file/content/javascript/data 等本地或危险 scheme；
 * 2. **SSRF 防护**：拒环回/私网/链路本地/任意本地地址（127./10./192.168./172.16-31./169.254./localhost/::1 等）；
 * 3. **域名白名单**（非空时）：host 须等于白名单域或其子域。
 *
 * 注：解析后判 IP 为标准做法；DNS rebinding 的「解析 IP 与实际请求绑定」加固属后续 refinement。
 */
object UrlSafety {

    sealed interface Verdict {
        data object Allowed : Verdict
        data class Rejected(val reason: String) : Verdict
    }

    /** 校验 URL。allowlist 为空=不做域名白名单（仍做 scheme + SSRF）；非空=host 须匹配。 */
    fun check(url: String, allowlist: Set<String> = emptySet()): Verdict {
        val uri = try {
            URI(url.trim())
        } catch (_: Exception) {
            return Verdict.Rejected("非法 URL：$url")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return Verdict.Rejected("禁止的 scheme：${scheme ?: "(无)"}（仅 http/https）")
        }
        val host = uri.host?.lowercase() ?: return Verdict.Rejected("缺少 host")
        if (isBlockedHost(host)) {
            return Verdict.Rejected("SSRF 防护：拒绝内网/环回/链路本地地址 $host")
        }
        if (allowlist.isNotEmpty() && !matchesAllowlist(host, allowlist)) {
            return Verdict.Rejected("域名不在白名单：$host")
        }
        return Verdict.Allowed
    }

    /** host 是否命中白名单域（等于或为其子域）。白名单域本身须是合法域名（不含 scheme/path）。 */
    fun matchesAllowlist(host: String, allowlist: Set<String>): Boolean {
        val h = host.lowercase().trimEnd('.')
        return allowlist.any { entry ->
            val e = entry.lowercase().trim().trimEnd('.')
            e.isNotEmpty() && (h == e || h.endsWith(".$e"))
        }
    }

    /** SSRF：环回/私网/链路本地/任意本地/IPv6 ULA 一律拒绝；解析失败也拒绝（fail-closed）。 */
    fun isBlockedHost(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        if (h == "localhost" || h.endsWith(".localhost")) return true
        val addrs = try {
            InetAddress.getAllByName(h)
        } catch (_: Exception) {
            return true // 解析失败 fail-closed
        }
        return addrs.any { addr ->
            addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress ||
                addr.isAnyLocalAddress || isExtraPrivate(addr)
        }
    }

    /** 补充私网段：IPv4 CGNAT 100.64/10、IPv6 ULA fc00::/7。 */
    private fun isExtraPrivate(addr: InetAddress): Boolean {
        val b = addr.address
        if (b.size == 4) {
            val first = b[0].toInt() and 0xFF
            val second = b[1].toInt() and 0xFF
            if (first == 100 && second in 64..127) return true // 100.64.0.0/10
        }
        if (b.size == 16) {
            if ((b[0].toInt() and 0xFE) == 0xFC) return true // fc00::/7 ULA
        }
        return false
    }
}