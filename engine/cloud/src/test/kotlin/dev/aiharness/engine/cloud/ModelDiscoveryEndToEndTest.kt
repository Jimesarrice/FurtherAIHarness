package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.CapabilitySource
import dev.aiharness.core.engine.ThinkingForm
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
 * 真实端到端：本地 Ollama（127.0.0.1:11434）模型发现 + 能力档案初始猜测。
 *
 * 门禁：Ollama 不可达时 Assume 跳过（不红），可达时必真跑（本地/自托管优先，无需云 key）。
 * 模型名可用 -Daih.ollama.model=... 覆盖。留档 build/discovery-e2e/，交付复制到 docs/evidence/m1/discovery/。
 *
 * 实证口径（2026-11-13，Ollama 0.40.11）：
 * - /v1/models 返回 OpenAI 形态 data[]（id 有、无 context_length）→ 归一 contextWindow=null；
 * - 根 /models（无 /v1）→ 404，/v1/models → 200：真实 baseUrl 歧义补 /v1 重试成立；
 * - 内置目录 Ollama 规则按 :11434 命中，无静态候选（模型因人而异，须实时拉取）。
 */
class ModelDiscoveryEndToEndTest {

    companion object {
        private const val ROOT = "http://127.0.0.1:11434"
        private const val BASE = "$ROOT/v1"
        private val MODEL: String = System.getProperty("aih.ollama.model", "Q3.5-9B:latest")

        private fun ollamaUp(): Boolean = try {
            val conn = URL("$ROOT/api/tags").openConnection() as HttpURLConnection
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            val ok = conn.responseCode == 200
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
        }
    }

    private val discovery = ModelDiscovery()

    @BeforeTest
    fun gate() {
        Assume.assumeTrue("本地 Ollama 不可达，跳过模型发现真实端到端", ollamaUp())
    }

    private fun transcript(name: String, result: DiscoveryResult, wallMs: Long) {
        val dir = File("build/discovery-e2e")
        dir.mkdirs()
        val sb = StringBuilder()
        sb.appendLine("""{"_meta":true,"wallMs":$wallMs,"manualFallback":${result.manualFallback},"fromCatalog":${result.fromCatalog},"baseUrlUsed":"${result.baseUrlUsed}","count":${result.models.size}}""")
        for (m in result.models) sb.appendLine(m.toString())
        File(dir, "$name.jsonl").writeText(sb.toString())
    }

    @Test
    fun discoverListsRealModels() = runTest(timeout = 30.seconds) {
        val t0 = System.currentTimeMillis()
        val result = discovery.discover(BASE, ProviderProtocol.OPENAI)
        val wall = System.currentTimeMillis() - t0
        transcript("discover-v1", result, wall)

        assertFalse(result.manualFallback, "Ollama /v1/models 可达，不应降级")
        assertFalse(result.fromCatalog, "应实时拉取而非内置候选")
        assertTrue(result.models.any { it.id == MODEL }, "应含 $MODEL，实际：${result.models.map { it.id }}")
        assertEquals(BASE, result.baseUrlUsed)
        File("build/discovery-e2e/models.txt").writeText(result.models.joinToString("\n") { "${it.id}\tctx=${it.contextWindow}\tout=${it.maxOutput}" })
    }

    @Test
    fun discoverRetriesAlternateBaseUrl() = runTest(timeout = 30.seconds) {
        // 故意填到根（无 /v1）：第一候选 /models 真实 404 → 自动补 /v1 重试成功。
        val t0 = System.currentTimeMillis()
        val result = discovery.discover(ROOT, ProviderProtocol.OPENAI)
        val wall = System.currentTimeMillis() - t0
        transcript("discover-retry", result, wall)

        assertFalse(result.manualFallback)
        assertTrue(result.models.any { it.id == MODEL }, "补 /v1 重试后应含 $MODEL")
        assertEquals(BASE, result.baseUrlUsed, "成功基址应是补 /v1 后的形态")
    }

    @Test
    fun capabilitiesForRealModels() = runTest(timeout = 30.seconds) {
        val result = discovery.discover(BASE, ProviderProtocol.OPENAI)
        val byId = result.models.associateBy { it.id }
        val sb = StringBuilder()

        // 目标模型：能力档案可生成（Q3.5 前缀未命中规则→保守默认，source=BUILTIN_RULE）
        val target = discovery.capabilitiesFor(byId[MODEL] ?: DiscoveredModel(MODEL))
        assertEquals(CapabilitySource.BUILTIN_RULE, target.source)
        sb.appendLine("$MODEL -> form=${target.thinking.form} ctx=${target.contextWindow} vision=${target.vision}")

        // 若环境含 Qwen-VL：猜测应命中 vision + BUDGET（模型 ID 前缀规则）
        byId.keys.firstOrNull { it.lowercase().startsWith("qwen") && it.lowercase().contains("vl") }?.let { id ->
            val caps = discovery.capabilitiesFor(byId[id]!!)
            assertTrue(caps.vision, "$id 应猜中 vision")
            assertEquals(ThinkingForm.BUDGET, caps.thinking.form, "$id 应猜中 BUDGET 思考形态")
            sb.appendLine("$id -> form=${caps.thinking.form} vision=${caps.vision}")
        }
        // 若环境含 deepseek-r1：猜测应命中 FIXED（自动思考）
        byId.keys.firstOrNull { it.lowercase().startsWith("deepseek-r1") }?.let { id ->
            val caps = discovery.capabilitiesFor(byId[id]!!)
            assertEquals(ThinkingForm.FIXED, caps.thinking.form, "$id 应猜中 FIXED")
            sb.appendLine("$id -> form=${caps.thinking.form}")
        }
        File("build/discovery-e2e").mkdirs()
        File("build/discovery-e2e/capabilities.txt").writeText(sb.toString())
    }
}