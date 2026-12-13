package dev.aiharness.engine.cloud

import dev.aiharness.agent.AgentConfig
import dev.aiharness.agent.AgentEvent
import dev.aiharness.agent.AgentLoop
import dev.aiharness.agent.CalculateTool
import dev.aiharness.agent.DatetimeTool
import dev.aiharness.agent.ToolRegistry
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
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * 真实工具循环端到端：本地 Ollama（127.0.0.1:11434）+ Q3.5-9B:latest（支持 tools）+ AgentLoop + 内置工具。
 *
 * 门禁：Ollama 不可达或模型不在列时 Assume 跳过（不红），可达时必真跑（本地/自托管，无需云 key）。
 * 模型名 -Daih.ollama.model 覆盖。留档 build/agent-e2e/，交付复制到 docs/evidence/m1/agent/。
 *
 * 实证口径（2026-11-13，Ollama 0.40.11，本人 curl 先验）：Q3.5 对「用 calculate 算 23*45」
 * 返回 finish_reason=tool_calls + tool_calls[calculate{expression:"23 * 45"}]。
 * 本测试验证完整 function-calling 循环：模型 tool_calls → 循环执行工具 → 结果回喂 → 模型最终作答。
 */
class AgentToolLoopEndToEndTest {

    companion object {
        private const val BASE = "http://127.0.0.1:11434/v1"
        private val MODEL: String = System.getProperty("aih.ollama.model", "Q3.5-9B:latest")

        private fun modelReady(): Boolean = try {
            val conn = URL("http://127.0.0.1:11434/api/tags").openConnection() as HttpURLConnection
            conn.connectTimeout = 2000
            conn.readTimeout = 3000
            val body = if (conn.responseCode == 200) conn.inputStream.bufferedReader().readText() else null
            conn.disconnect()
            body?.contains(MODEL) == true
        } catch (_: Exception) {
            false
        }
    }

    private val adapter = OpenAiCompatAdapter(
        OpenAiCompatConfig(baseUrl = BASE, thinkingProfile = ThinkingProfile.OLLAMA)
    )
    private val registry = ToolRegistry(listOf(CalculateTool.definition, DatetimeTool.definition))

    @BeforeTest
    fun gate() {
        Assume.assumeTrue("本地 Ollama 不可达或 $MODEL 不在列，跳过工具循环真实端到端", modelReady())
    }

    private fun req(prompt: String) = GenerateRequest(
        model = MODEL,
        messages = listOf(ChatMessage(Role.USER, prompt)),
        sampling = SamplingParams(maxTokens = 512, temperature = 0.7f),
        thinkingLevel = ThinkingLevel.OFF,
    )

    private fun transcript(name: String, events: List<AgentEvent>, wallMs: Long) {
        val dir = File("build/agent-e2e")
        dir.mkdirs()
        val sb = StringBuilder()
        sb.appendLine("""{"_meta":true,"model":"$MODEL","wallMs":$wallMs,"events":${events.size}}""")
        for (e in events) {
            when (e) {
                is AgentEvent.ToolExecuted -> sb.appendLine("ToolExecuted: ${e.call.name}(${e.call.argumentsJson}) -> ${e.result.content} (error=${e.result.isError})")
                is AgentEvent.Completed -> sb.appendLine("Completed: iterations=${e.iterations} finish=${e.finishReason}")
                is AgentEvent.Nudge -> sb.appendLine("Nudge: ${e.message}")
                is AgentEvent.ModelChunk -> {
                    val c = e.chunk
                    if (c is StreamChunk.TextDelta) sb.append("TextDelta: ${c.text}\n")
                }
                else -> Unit
            }
        }
        File(dir, "$name.txt").writeText(sb.toString())
    }

    private fun finalText(events: List<AgentEvent>): String =
        events.filterIsInstance<AgentEvent.ModelChunk>()
            .map { it.chunk }
            .filterIsInstance<StreamChunk.TextDelta>()
            .joinToString("") { it.text }

    @Test
    fun calculateToolLoop() = runTest(timeout = 180.seconds) {
        val t0 = System.currentTimeMillis()
        val events = AgentLoop(adapter, registry, config = AgentConfig(maxIterations = 6))
            .run(req("What is 23 multiplied by 45? You must use the calculate tool to compute it, then state the final number."))
            .toList()
        val wall = System.currentTimeMillis() - t0
        transcript("calculate-loop", events, wall)

        val executed = events.filterIsInstance<AgentEvent.ToolExecuted>()
        assertTrue(executed.any { it.call.name == "calculate" }, "模型应调用 calculate 工具，实际事件：$executed")
        assertTrue(executed.any { it.call.name == "calculate" && it.result.content == "1035" && !it.result.isError }, "calculate 应算出 1035")
        assertTrue(events.any { it is AgentEvent.Completed }, "循环应正常收尾")
        assertTrue(finalText(events).contains("1035"), "最终作答应含 1035，实际：${finalText(events)}")
    }

    @Test
    fun datetimeToolLoop() = runTest(timeout = 180.seconds) {
        val t0 = System.currentTimeMillis()
        val events = AgentLoop(adapter, registry, config = AgentConfig(maxIterations = 6))
            .run(req("What is the current date and time in UTC? You must use the datetime tool with timezone UTC, then report the result."))
            .toList()
        val wall = System.currentTimeMillis() - t0
        transcript("datetime-loop", events, wall)

        val executed = events.filterIsInstance<AgentEvent.ToolExecuted>()
        assertTrue(executed.any { it.call.name == "datetime" && !it.result.isError }, "模型应调用 datetime 工具且成功，实际：$executed")
        assertTrue(events.any { it is AgentEvent.Completed }, "循环应正常收尾")
        assertTrue(finalText(events).isNotBlank(), "最终作答应非空")
    }
}