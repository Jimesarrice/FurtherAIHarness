package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assume
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * 真实端到端：本地 Ollama（127.0.0.1:11434）的 **Anthropic 兼容层** /v1/messages + Q3.5-9B:latest。
 *
 * 门禁策略：Ollama 不可达时 Assume 跳过（不红），可达时**必须真跑**——
 * 这是「集成要真实模型端到端实测」「本地/自托管优先」的落点，不是 mock，也不需云端密钥。
 * 模型名可用 -Daih.anthropic.model=... 覆盖。
 *
 * 留档：每个用例的完整 StreamChunk 序列写入 build/anthropic-e2e/<name>.jsonl，
 * 交付时复制到 docs/evidence/m1/。
 *
 * 实证口径（2026-11-13，Ollama 0.40.11，Anthropic 兼容层）：
 * - /v1/messages 流式事件齐全：message_start→content_block_start→content_block_delta
 *   (thinking_delta/text_delta/input_json_delta)→content_block_stop→message_delta→message_stop；
 *   每条带 event: 行，data 内自带 type（适配器按 type 派发，忽略 event 行）；
 * - thinking:{type:disabled} 关思考直出正文；enabled/adaptive 均被接受并产出 thinking；
 *   output_config.effort 六值（low/medium/high/xhigh/max）全收，不 400；
 * - /v1/models 返回 OpenAI 形态（id 有、display_name 缺）→ 适配器 ignoreUnknownKeys 容忍；
 * - /v1/messages/count_tokens **未实现**（实测 404）→ 记缺口，并验真实 404 归一为 MODEL_NOT_FOUND；
 * - usage：message_start 带 input_tokens，message_delta 带 output_tokens（Ollama 亦在 delta 重复 input）。
 */
class AnthropicEndToEndTest {

    companion object {
        private const val BASE = "http://127.0.0.1:11434/v1"
        private val MODEL: String = System.getProperty("aih.anthropic.model", "Q3.5-9B:latest")

        private fun ollamaUp(): Boolean = try {
            val conn = URL("http://127.0.0.1:11434/api/tags").openConnection() as HttpURLConnection
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            val ok = conn.responseCode == 200
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
        }
    }

    private val adapter = AnthropicAdapter(
        AnthropicConfig(baseUrl = BASE, apiKeyProvider = { "ollama" }, thinkingForm = AnthropicThinkingForm.ADAPTIVE)
    )

    private val budgetAdapter = AnthropicAdapter(
        AnthropicConfig(baseUrl = BASE, apiKeyProvider = { "ollama" }, thinkingForm = AnthropicThinkingForm.BUDGET)
    )

    @BeforeTest
    fun gate() {
        Assume.assumeTrue("本地 Ollama 不可达，跳过 Anthropic 真实端到端", ollamaUp())
    }

    private fun req(prompt: String, level: ThinkingLevel, maxTokens: Int) = GenerateRequest(
        model = MODEL,
        messages = listOf(ChatMessage(Role.USER, prompt)),
        sampling = SamplingParams(maxTokens = maxTokens, temperature = 0.7f),
        thinkingLevel = level,
    )

    private fun transcript(name: String, chunks: List<StreamChunk>, wallMs: Long) {
        val dir = File("build/anthropic-e2e")
        dir.mkdirs()
        val sb = StringBuilder()
        sb.appendLine("""{"_meta":true,"model":"$MODEL","wallMs":$wallMs,"chunks":${chunks.size}}""")
        for (c in chunks) sb.appendLine(c.toString())
        File(dir, "$name.jsonl").writeText(sb.toString())
    }

    @Test
    fun listModelsContainsTarget() = runTest(timeout = 30.seconds) {
        val models = adapter.listModels()
        assertTrue(models.any { it.id == MODEL }, "模型列表应含 $MODEL，实际：${models.map { it.id }}")
        transcript("listModels", emptyList(), 0)
        File("build/anthropic-e2e/listModels.txt").writeText(models.joinToString("\n") { "${it.id}\t${it.ownedBy}" })
    }

    @Test
    fun thinkingOffProducesText() = runTest(timeout = 180.seconds) {
        val t0 = System.currentTimeMillis()
        val chunks = adapter.stream(req("只回复两个字：你好。不要解释。", ThinkingLevel.OFF, 256)).toList()
        val wall = System.currentTimeMillis() - t0
        transcript("thinkingOff", chunks, wall)

        assertTrue(chunks.none { it is StreamChunk.Error }, "不应有错误：$chunks")
        val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertTrue(text.isNotBlank(), "关闭思考（adaptive→disabled）应直出正文，实际 chunks=$chunks")
        val finish = chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertTrue(finish.reason == FinishReason.STOP || finish.reason == FinishReason.LENGTH)
        val usage = chunks.filterIsInstance<StreamChunk.Usage>().single()
        assertTrue(usage.usage.inputTokens > 0, "message_start 应报输入用量")
    }

    @Test
    fun thinkingMediumProducesReasoning() = runTest(timeout = 300.seconds) {
        val t0 = System.currentTimeMillis()
        val chunks = adapter.stream(req("9.11 和 9.9 哪个大？简短回答。", ThinkingLevel.MEDIUM, 1024)).toList()
        val wall = System.currentTimeMillis() - t0
        transcript("thinkingMedium", chunks, wall)

        assertTrue(chunks.none { it is StreamChunk.Error }, "不应有错误：$chunks")
        val reasoning = chunks.filterIsInstance<StreamChunk.ReasoningDelta>()
        assertTrue(reasoning.isNotEmpty(), "中档思考（adaptive effort=medium）应产出 ReasoningDelta")
        val finish = chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertTrue(finish.reason == FinishReason.STOP || finish.reason == FinishReason.LENGTH)
    }

    @Test
    fun allSixLevelsAccepted() = runTest(timeout = 300.seconds) {
        val results = ArrayList<String>()
        for (level in ThinkingLevel.entries) {
            val t0 = System.currentTimeMillis()
            val chunks = adapter.stream(req("hi", level, 8)).toList()
            val wall = System.currentTimeMillis() - t0
            transcript("level-${level.wireKey}", chunks, wall)
            val err = chunks.filterIsInstance<StreamChunk.Error>()
            assertTrue(err.isEmpty(), "档位 ${level.wireKey} 不应报错：$err")
            assertTrue(chunks.any { it is StreamChunk.Finish }, "档位 ${level.wireKey} 应有 Finish")
            results.add("${level.wireKey}: ok ${wall}ms chunks=${chunks.size}")
        }
        File("build/anthropic-e2e/levels-summary.txt").writeText(results.joinToString("\n"))
    }

    @Test
    fun budgetFormEnabledProducesReasoning() = runTest(timeout = 180.seconds) {
        // 旧家族形态：thinking:{type:enabled,budget_tokens:4096}，max_tokens 联动抬到 5120。
        val t0 = System.currentTimeMillis()
        val chunks = budgetAdapter.stream(req("9.11 和 9.9 哪个大？简短回答。", ThinkingLevel.LOW, 64)).toList()
        val wall = System.currentTimeMillis() - t0
        transcript("budgetEnabled", chunks, wall)

        assertTrue(chunks.none { it is StreamChunk.Error }, "budget 形态不应报错：$chunks")
        val reasoning = chunks.filterIsInstance<StreamChunk.ReasoningDelta>()
        assertTrue(reasoning.isNotEmpty(), "enabled+budget_tokens 应产出 ReasoningDelta")
        assertTrue(chunks.any { it is StreamChunk.Finish }, "应有 Finish")
    }

    @Test
    fun countTokensEndpointNormalized() = runTest(timeout = 30.seconds) {
        // Ollama 0.40.11 Anthropic 兼容层未实现 count_tokens（实测 404）。
        // 验证适配器把真实 404 归一为 MODEL_NOT_FOUND；若端点支持则应返回正数（前向兼容）。
        val result = runCatching { adapter.countTokens(req("你好", ThinkingLevel.OFF, 64)) }
        val ex = result.exceptionOrNull()
        if (ex != null) {
            assertIs<AnthropicException>(ex)
            assertEquals(LlmErrorCode.MODEL_NOT_FOUND, ex.failure.code)
            assertEquals(404, ex.failure.rawStatus)
            transcript("countTokens-404", emptyList(), 0)
            File("build/anthropic-e2e/countTokens.txt").writeText("Ollama Anthropic 兼容层未实现 count_tokens：HTTP 404 → MODEL_NOT_FOUND（缺口）")
        } else {
            assertTrue(result.getOrThrow() > 0, "count_tokens 支持时应返回正数")
            transcript("countTokens-ok", emptyList(), 0)
            File("build/anthropic-e2e/countTokens.txt").writeText("count_tokens=${result.getOrThrow()}")
        }
    }
}