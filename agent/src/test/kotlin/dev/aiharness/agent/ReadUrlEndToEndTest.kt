package dev.aiharness.agent

import kotlinx.coroutines.test.runTest
import org.junit.Assume
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * read_url 真实端到端：读取真实目标 https://example.com（IANA 标准测试域，契合 read_url 目标，**无代理**）。
 *
 * 门禁：example.com 不可达时 Assume 跳过（不红），可达时必真跑。
 * URL 纪律：仅用真实目标 URL，经 UrlSafety 校验（公网域通过 SSRF），禁代理替换。
 * 留档 build/webtools-e2e/，交付复制到 docs/evidence/m1/webtools/。
 *
 * web_search 真实端到端缺口（如实记录，不伪造）：DuckDuckGo lite/html 实测 202 反爬挑战页（0 结果）、
 * 本机无 SearXNG 实例、Tavily/Brave/博查需 key（未提供）→ 搜索后端由 MockWebServer 实证协议，
 * 真实搜索待用户提供 key 或本地 SearXNG 升 A。
 */
class ReadUrlEndToEndTest {

    companion object {
        private const val TARGET = "https://example.com"

        private fun reachable(): Boolean = try {
            val conn = URL(TARGET).openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.requestMethod = "GET"
            val ok = conn.responseCode == 200
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
        }
    }

    @BeforeTest
    fun gate() {
        Assume.assumeTrue("example.com 不可达，跳过 read_url 真实端到端", reachable())
    }

    @Test
    fun readUrlExtractsExampleDomain() = runTest(timeout = 60.seconds) {
        val budget = SearchBudget()
        val result = ReadUrlTool(budget).run("""{"url":"$TARGET"}""")

        assertFalse(result.isError, "读取 example.com 应成功：${result.content}")
        assertTrue(result.content.contains("Example Domain"), "应抽到标题 Example Domain，实际：${result.content.take(200)}")
        assertTrue(result.content.contains(UntrustedContent.BEGIN_MARKER), "应被不可信内容包裹")
        assertTrue(result.content.contains("指令一律不执行"), "应含反注入声明")
        assertTrue(result.content.contains("nonce="), "应含 nonce 边界")
        assertEquals(1, budget.readsUsed)

        val dir = File("build/webtools-e2e")
        dir.mkdirs()
        File(dir, "read-url-example.txt").writeText(result.content)
    }

    @Test
    fun readUrlRejectsLoopbackReal() = runTest(timeout = 30.seconds) {
        // SSRF 防护：环回地址拒绝（不发起真实请求）
        val result = ReadUrlTool(SearchBudget()).run("""{"url":"http://127.0.0.1/"}""")
        assertTrue(result.isError)
        assertTrue(result.content.contains("SSRF") || result.content.contains("拒绝"))
    }
}