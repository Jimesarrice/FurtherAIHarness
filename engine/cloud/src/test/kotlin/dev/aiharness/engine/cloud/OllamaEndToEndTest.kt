package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.FinishReason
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
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * 真实端到端：本地 Ollama（127.0.0.1:11434）+ Q3.5-9B:latest。
 *
 * 门禁策略：Ollama 不可达时 Assume 跳过（不红），可达时**必须真跑**——
 * 这是「集成要真实模型端到端实测」的落点，不是 mock。
 * 模型名可用 -Daih.ollama.model=... 覆盖。
 *
 * 留档：每个用例的完整 StreamChunk 序列写入 build/ollama-e2e/<name>.jsonl，
 * 交付时复制到 docs/evidence/m1/。
 *
 * 实证口径（2026-11-12，Ollama 0.40.11）：
 * - 思考字段是 delta.reasoning（非 reasoning_content）；
 * - reasoning_effort 七值全收；none 关思考；minimal 仍思考；
 * - stream_options.include_usage 生效，尾块带 usage（无 reasoning 细分）。
 */
class OllamaEndToEndTest {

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
        Assume.assumeTrue("本地 Ollama 不可达，跳过真实端到端", ollamaUp())
    }

    private fun req(prompt: String, level: ThinkingLevel, maxTokens: Int) = GenerateRequest(
        model = MODEL,
        messages = listOf(ChatMessage(Role.USER, prompt)),
        sampling = SamplingParams(maxTokens = maxTokens, temperature = 0.7f),
        thinkingLevel = level,
    )

    private fun transcript(name: String, chunks: List<StreamChunk>, wallMs: Long) {
        val dir = File("build/ollama-e2e")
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
        File("build/ollama-e2e/listModels.txt").writeText(models.joinToString("\n") { "${it.id}\t${it.ownedBy}" })
    }

    @Test
    fun thinkingOffProducesText() = runTest(timeout = 180.seconds) {
        val t0 = System.currentTimeMillis()
        val chunks = adapter.stream(req("只回复两个字：你好。不要解释。", ThinkingLevel.OFF, 128)).toList()
        val wall = System.currentTimeMillis() - t0
        transcript("thinkingOff", chunks, wall)

        assertTrue(chunks.none { it is StreamChunk.Error }, "不应有错误：$chunks")
        val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertTrue(text.isNotBlank(), "关闭思考应直接产出正文，实际 chunks=$chunks")
        val finish = chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertTrue(finish.reason == FinishReason.STOP || finish.reason == FinishReason.LENGTH)
        val usage = chunks.filterIsInstance<StreamChunk.Usage>().single()
        assertTrue(usage.usage.inputTokens > 0, "include_usage 应报输入用量")
    }

    @Test
    fun thinkingMediumProducesReasoning() = runTest(timeout = 300.seconds) {
        val t0 = System.currentTimeMillis()
        val chunks = adapter.stream(req("9.11 和 9.9 哪个大？简短回答。", ThinkingLevel.MEDIUM, 1024)).toList()
        val wall = System.currentTimeMillis() - t0
        transcript("thinkingMedium", chunks, wall)

        assertTrue(chunks.none { it is StreamChunk.Error }, "不应有错误：$chunks")
        val reasoning = chunks.filterIsInstance<StreamChunk.ReasoningDelta>()
        assertTrue(reasoning.isNotEmpty(), "Q3.5 中档思考应产出 ReasoningDelta")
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
        File("build/ollama-e2e/levels-summary.txt").writeText(results.joinToString("\n"))
    }
}