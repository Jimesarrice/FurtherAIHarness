package dev.aiharness.engine.cloud

import dev.aiharness.agent.AgentConfig
import dev.aiharness.agent.AgentLoop
import dev.aiharness.agent.CalculateTool
import dev.aiharness.agent.ToolRegistry
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.ToolCallRef
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.MessageProjection
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.session.TurnRecovery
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
 * 真实端到端：事件日志驱动真实本地 Ollama（127.0.0.1:11434，**无代理**）工具循环 + deriveMessages 投影 + 中断恢复。
 *
 * 门禁：Ollama 不可达或模型不在列时 Assume 跳过（不红），可达时必真跑。
 * URL 纪律：仅本地 Ollama 真实端点，契合本地自托管实测目标。
 * 留档 build/session-e2e/，交付复制到 docs/evidence/m1/session/。
 */
class SessionLogEndToEndTest {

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

    @BeforeTest
    fun gate() {
        Assume.assumeTrue("本地 Ollama 不可达或 $MODEL 不在列，跳过事件日志真实端到端", modelReady())
    }

    @Test
    fun realToolLoopLoggedAndProjected() = runTest(timeout = 180.seconds) {
        val store = InMemoryEventStore()
        val registry = ToolRegistry(listOf(CalculateTool.definition))
        val loop = AgentLoop(adapter, registry, eventStore = store, sessionId = "e2e", config = AgentConfig(maxIterations = 6))
        val req = GenerateRequest(
            model = MODEL,
            messages = listOf(ChatMessage(Role.USER, "What is 23 multiplied by 45? You must use the calculate tool, then state the number.")),
            sampling = SamplingParams(maxTokens = 512, temperature = 0.0f),
            thinkingLevel = ThinkingLevel.OFF,
        )
        loop.run(req).toList()

        val events = store.events("e2e")
        assertTrue(events.first().event is SessionEvent.TurnStart, "首事件应 TurnStart")
        assertTrue(events.last().event is SessionEvent.TurnEnd, "末事件应 TurnEnd")
        assertTrue(events.any { it.event is SessionEvent.ToolResult && (it.event as SessionEvent.ToolResult).content == "1035" }, "应落库 calculate 结果 1035")

        // deriveMessages 投影重建对话（模型可见⟺已落库）
        val msgs = MessageProjection.deriveMessages(events)
        assertTrue(msgs.any { it.role == Role.TOOL && it.content == "1035" }, "投影应含工具结果 1035")
        assertTrue(msgs.any { it.role == Role.ASSISTANT }, "投影应含助手消息")

        val dir = File("build/session-e2e")
        dir.mkdirs()
        val sb = StringBuilder()
        for (le in events) sb.appendLine("seq=${le.seq} ${le.event}")
        sb.appendLine("--- projection ---")
        for (m in msgs) sb.appendLine("${m.role}: ${m.content.take(120)} toolCalls=${m.toolCalls.size} toolCallId=${m.toolCallId}")
        File(dir, "tool-loop-log.txt").writeText(sb.toString())
    }

    @Test
    fun interruptedTurnRecoveryContinuesSession() = runTest(timeout = 30.seconds) {
        // 模拟进程被杀：turn 已开始、助手发起 tool call，但工具结果与 turn/end 未落库
        val store = InMemoryEventStore()
        store.append("s", SessionEvent.TurnStart("t1"))
        store.append("s", SessionEvent.UserMessage("算 23*45"))
        store.append("s", SessionEvent.AssistantStep("", toolCalls = listOf(ToolCallRef("c1", "calculate", """{"expression":"23*45"}"""))))

        // 恢复：扫描未闭合 turn → 补合成 tool 错误 + turn/end
        val synthetic = TurnRecovery.closeInterruptedTurns(store.events("s"))
        assertTrue(synthetic.isNotEmpty(), "应产生合成事件")
        synthetic.forEach { store.append("s", it) }

        val events = store.events("s")
        assertTrue(events.any { it.event is SessionEvent.TurnEnd }, "恢复后应有 turn/end")
        val msgs = MessageProjection.deriveMessages(events)
        assertTrue(msgs.any { it.role == Role.TOOL && it.toolCallId == "c1" }, "投影应含补合成的工具结果，会话可继续")

        val dir = File("build/session-e2e")
        dir.mkdirs()
        File(dir, "recovery.txt").writeText(events.joinToString("\n") { "seq=${it.seq} ${it.event}" })
    }
}