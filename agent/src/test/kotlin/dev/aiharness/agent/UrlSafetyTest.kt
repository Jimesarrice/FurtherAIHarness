package dev.aiharness.agent

import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * URL 安全（08 分册 §3）：SSRF 防护 + scheme 白名单 + 域名白名单。
 * 用字面 IP 测试避免 DNS 依赖；真实域名解析在 e2e 验证。
 */
class UrlSafetyTest {

    private fun rejected(url: String, allowlist: Set<String> = emptySet()): Boolean =
        UrlSafety.check(url, allowlist) is UrlSafety.Verdict.Rejected

    // ── SSRF 防护 ───────────────────────────────────────────────────────────

    @Test
    fun blockLoopback() {
        assertTrue(rejected("http://127.0.0.1/"))
        assertTrue(rejected("http://localhost/"))
        assertTrue(rejected("http://127.0.0.1:11434/v1"))
    }

    @Test
    fun blockPrivateRanges() {
        assertTrue(rejected("http://10.0.0.1/"))
        assertTrue(rejected("http://192.168.1.1/"))
        assertTrue(rejected("http://172.16.0.1/"))
        assertTrue(rejected("http://172.31.255.255/"))
    }

    @Test
    fun blockLinkLocal() {
        assertTrue(rejected("http://169.254.1.1/"))
    }

    @Test
    fun blockIpv6Loopback() {
        assertTrue(rejected("http://[::1]/"))
    }

    @Test
    fun blockAnyLocal() {
        assertTrue(rejected("http://0.0.0.0/"))
    }

    @Test
    fun blockCgnat() {
        assertTrue(rejected("http://100.64.0.1/"))
    }

    @Test
    fun allowPublicIp() {
        // example.com 的公网 IP（字面，无 DNS）
        assertIs<UrlSafety.Verdict.Allowed>(UrlSafety.check("http://93.184.216.34/"))
        assertIs<UrlSafety.Verdict.Allowed>(UrlSafety.check("https://93.184.216.34/path"))
    }

    // ── scheme 白名单 ───────────────────────────────────────────────────────

    @Test
    fun blockDangerousSchemes() {
        assertTrue(rejected("file:///etc/passwd"))
        assertTrue(rejected("content://media/external"))
        assertTrue(rejected("javascript:alert(1)"))
        assertTrue(rejected("ftp://example.com/"))
        assertTrue(rejected("data:text/html,hi"))
    }

    @Test
    fun allowHttpHttps() {
        assertIs<UrlSafety.Verdict.Allowed>(UrlSafety.check("http://93.184.216.34/"))
        assertIs<UrlSafety.Verdict.Allowed>(UrlSafety.check("https://93.184.216.34/"))
    }

    // ── 域名白名单 ──────────────────────────────────────────────────────────

    @Test
    fun allowlistEnforced() {
        assertIs<UrlSafety.Verdict.Allowed>(UrlSafety.check("http://93.184.216.34/", setOf("93.184.216.34")))
        assertTrue(rejected("http://93.184.216.34/", setOf("other.com")))
    }

    @Test
    fun allowlistSubdomainMatching() {
        assertTrue(UrlSafety.matchesAllowlist("example.com", setOf("example.com")))
        assertTrue(UrlSafety.matchesAllowlist("www.example.com", setOf("example.com")))
        assertTrue(UrlSafety.matchesAllowlist("a.b.example.com", setOf("example.com")))
        assertFalse(UrlSafety.matchesAllowlist("evil.com", setOf("example.com")))
        assertFalse(UrlSafety.matchesAllowlist("notexample.com", setOf("example.com")))
        assertFalse(UrlSafety.matchesAllowlist("example.com.evil.com", setOf("example.com")))
    }

    @Test
    fun invalidUrlRejected() {
        assertTrue(rejected("not a url"))
        assertTrue(rejected("http://"))
    }
}