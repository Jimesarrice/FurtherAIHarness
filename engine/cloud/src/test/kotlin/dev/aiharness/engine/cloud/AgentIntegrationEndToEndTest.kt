package dev.aiharness.engine.cloud

import dev.aiharness.agent.AgentEvent
import dev.aiharness.agent.AgentLoop
import dev.aiharness.agent.AssistantPresets
import dev.aiharness.agent.ToolRegistry
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.MessageProjection
import dev.aiharness.core.session.SessionEvent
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
 * 真实端到端：runAssistant 助手集成驱动真实本地 Ollama（127.0.0.1:11434，**无代理**）。
 *
 * 门禁：Ollama 不可达或模型不在列时 Assume 跳过（不红），可达时必真跑。
 * URL 纪律：仅本地 Ollama 真实端点，契合本地自托管实测目标。
 * 留档 build/integration-e2e/，交付复制到 docs/evidence/m1/integration/。
 */
class AgentIntegrationEndToEndTest {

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
        Assume.assumeTrue("本地 Ollama 不可达或 $MODEL 不在列，跳过助手集成真实端到端", modelReady())
    }

    private fun finalText(events: List<AgentEvent>): String =
        events.filterIsInstance<AgentEvent.ModelChunk>()
            .map { it.chunk }
            .filterIsInstance<StreamChunk.TextDelta>()
            .joinToString("") { it.text }

    @Test
    fun runAssistantTranslationHonored() = runTest(timeout = 180.seconds) {
        // runAssistant 自动装配翻译助手 system 提示词驱动真实模型，验证被遵守（只输出译文）。
        val events = AgentLoop(adapter, ToolRegistry())
            .runAssistant(AssistantPresets.TRANSLATION.copy(thinkingLevel = ThinkingLevel.OFF), "把「你好世界」翻译成英文。", fallbackModel = MODEL, maxTokens = 512)
            .toList()
        val text = finalText(events)
        assertTrue(text.lowercase().contains("hello"), "翻译助手应输出含 Hello 的译文，实际：$text")
        assertTrue(events.any { it is AgentEvent.Completed }, "循环应正常收尾")

        val dir = File("build/integration-e2e")
        dir.mkdirs()
        File(dir, "runassistant-translation.txt").writeText(text)
    }

    @Test
    fun runAssistantWithEventLogProjects() = runTest(timeout = 180.seconds) {
        val store = InMemoryEventStore()
        val events = AgentLoop(adapter, ToolRegistry(), eventStore = store, sessionId = "e2e")
            .runAssistant(AssistantPresets.GENERAL.copy(thinkingLevel = ThinkingLevel.OFF), "用一句话说明什么是事件日志。", fallbackModel = MODEL, maxTokens = 512)
            .toList()
        assertTrue(events.any { it is AgentEvent.Completed })

        val logged = store.events("e2e")
        assertTrue(logged.first().event is SessionEvent.TurnStart)
        assertTrue(logged.last().event is SessionEvent.TurnEnd)
        assertTrue(logged.any { it.event is SessionEvent.UserMessage })
        val msgs = MessageProjection.deriveMessages(logged)
        assertTrue(msgs.any { it.role == Role.USER })
        assertTrue(msgs.any { it.role == Role.ASSISTANT && it.content.isNotBlank() })

        val dir = File("build/integration-e2e")
        dir.mkdirs()
        File(dir, "runassistant-eventlog.txt").writeText(logged.joinToString("\n") { "seq=${it.seq} ${it.event}" })
    }
}