package dev.aiharness.engine.cloud

import dev.aiharness.core.context.BudgetInput
import dev.aiharness.core.context.ContextBudgetCalculator
import dev.aiharness.core.context.TokenMeter
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.GenerateRequest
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
import kotlin.math.max
import kotlin.math.min
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * 真实端到端：本地 Ollama（127.0.0.1:11434）真实 chat → 响应 usage → TokenMeter 回填校准 + 预算分配。
 *
 * 门禁：Ollama 不可达时 Assume 跳过（不红），可达时必真跑（本地/自托管优先，无需云 key）。
 * 模型名 -Daih.ollama.model 覆盖。留档 build/context-e2e/，交付复制到 docs/evidence/m1/context/。
 *
 * 实证口径（2026-11-13，Ollama 0.40.11 + Q3.5-9B:latest）：
 * - 启发式估算与真实 input tokens 同量级（中文密度按 1.5 字/token）；
 * - usage 回填后校准系数按 EMA 公式收敛（factor=clamp(0.7+0.3×actual/raw)）；
 * - 真实 token 数代入预算分配，历史预算非负且总预算容纳真实输入。
 */
class ContextCalibrationEndToEndTest {

    companion object {
        private const val BASE = "http://127.0.0.1:11434/v1"
        private val MODEL: String = System.getProperty("aih.ollama.model", "Q3.5-9B:latest")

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

    private val adapter = OpenAiCompatAdapter(
        OpenAiCompatConfig(baseUrl = BASE, thinkingProfile = ThinkingProfile.OLLAMA)
    )

    @BeforeTest
    fun gate() {
        Assume.assumeTrue("本地 Ollama 不可达，跳过上下文计量真实端到端", ollamaUp())
    }

    private suspend fun chat(prompt: String, maxTokens: Int): List<StreamChunk> {
        val req = GenerateRequest(
            model = MODEL,
            messages = listOf(ChatMessage(Role.USER, prompt)),
            sampling = SamplingParams(maxTokens = maxTokens, temperature = 0.7f),
            thinkingLevel = ThinkingLevel.OFF,
        )
        return adapter.stream(req).toList()
    }

    private fun transcript(name: String, lines: List<String>) {
        val dir = File("build/context-e2e")
        dir.mkdirs()
        File(dir, "$name.txt").writeText(lines.joinToString("\n"))
    }

    @Test
    fun calibrateFromRealUsage() = runTest(timeout = 180.seconds) {
        val messages = listOf(ChatMessage(Role.USER, "用一句话介绍你自己。"))
        val meter = TokenMeter()
        val raw = meter.rawEstimateMessages(messages)
        val before = meter.estimateMessages(messages)

        val chunks = chat("用一句话介绍你自己。", 128)
        assertTrue(chunks.none { it is StreamChunk.Error }, "不应有错误：$chunks")
        val usage = chunks.filterIsInstance<StreamChunk.Usage>().single().usage
        assertTrue(usage.inputTokens > 0, "真实响应应报输入用量")

        meter.calibrate(messages, usage.inputTokens)
        val after = meter.estimateMessages(messages)

        // EMA 公式对真实 usage 核验：factor = clamp(1.0×0.7 + (actual/raw)×0.3, 0.5, 2.0)
        val expectedFactor = min(2.0, max(0.5, 0.7 + 0.3 * (usage.inputTokens / raw)))
        assertEquals(expectedFactor, meter.calibrationFactor, 1e-9)

        transcript(
            "calibration",
            listOf(
                "model=$MODEL",
                "prompt=用一句话介绍你自己。",
                "rawEstimate=$raw",
                "estimateBefore=$before",
                "actualInputTokens=${usage.inputTokens}",
                "actualOutputTokens=${usage.outputTokens}",
                "calibrationFactor=${meter.calibrationFactor}",
                "estimateAfter=$after",
            )
        )
    }

    @Test
    fun budgetAllocationWithRealUsage() = runTest(timeout = 180.seconds) {
        val prompt = "中国的首都是哪里？只回答城市名。"
        val messages = listOf(ChatMessage(Role.USER, prompt))
        val meter = TokenMeter()
        val estimate = meter.estimateMessages(messages)

        val chunks = chat(prompt, 64)
        assertTrue(chunks.none { it is StreamChunk.Error }, "不应有错误：$chunks")
        val usage = chunks.filterIsInstance<StreamChunk.Usage>().single().usage
        assertTrue(usage.inputTokens > 0)

        // 注意：Ollama 上报的 input_tokens 受前缀缓存影响（同一 prompt 跨跑会变化），
        // 故此处**不**对启发式估算与真实 input 做紧带宽断言（启发式精度由 TokenMeterTest 用已知输入单测）。
        // 本用例只验证「真实 usage → 预算分配」集成路径，并记录比值留档。

        // 真实 token 代入预算分配：userLimit=4096，预留输出=64
        val budget = ContextBudgetCalculator.compute(
            BudgetInput(contextWindow = null, userLimit = 4096, reservedOutput = 64)
        )
        assertTrue(budget.totalBudget >= usage.inputTokens, "总预算应容纳真实输入")
        assertTrue(budget.historyBudget > 0, "历史预算应为正")

        transcript(
            "ballpark-budget",
            listOf(
                "model=$MODEL",
                "prompt=$prompt",
                "heuristicEstimate=$estimate",
                "actualInputTokens=${usage.inputTokens}（受前缀缓存影响，跨跑可变）",
                "ratio(actual/estimate)=${usage.inputTokens.toDouble() / estimate}",
                "totalBudget=${budget.totalBudget}",
                "historyBudget=${budget.historyBudget}",
            )
        )
    }
}