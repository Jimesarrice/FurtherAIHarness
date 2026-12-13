package dev.aiharness.engine.cloud

import dev.aiharness.agent.AssistantPresets
import dev.aiharness.agent.PromptAssembler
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
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * 真实端到端：装配后的助手 system 提示词驱动真实本地 Ollama（127.0.0.1:11434，**无代理**），验证系统提示词被遵守。
 *
 * 门禁：Ollama 不可达或模型不在列时 Assume 跳过（不红），可达时必真跑。
 * URL 纪律：仅本地 Ollama 真实端点，契合本地自托管实测目标。
 * 留档 build/assistant-e2e/，交付复制到 docs/evidence/m1/assistants/。
 */
class PromptAssemblyEndToEndTest {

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
        Assume.assumeTrue("本地 Ollama 不可达或 $MODEL 不在列，跳过装配提示词真实端到端", modelReady())
    }

    @Test
    fun assembledTranslationPromptHonored() = runTest(timeout = 180.seconds) {
        // 翻译助手预设：装配为唯一 system 消息（含反注入条款），驱动真实模型只输出译文。
        val system = PromptAssembler().assemble(AssistantPresets.TRANSLATION)
        assertEquals(Role.SYSTEM, system.role)

        val req = GenerateRequest(
            model = MODEL,
            messages = listOf(system, ChatMessage(Role.USER, "把「你好世界」翻译成英文。")),
            sampling = SamplingParams(maxTokens = 128, temperature = 0.0f),
            thinkingLevel = ThinkingLevel.OFF,
        )
        val chunks = adapter.stream(req).toList()
        assertTrue(chunks.none { it is StreamChunk.Error }, "不应有错误：$chunks")
        val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertTrue(text.lowercase().contains("hello"), "翻译助手应输出含 Hello 的译文，实际：$text")

        val dir = File("build/assistant-e2e")
        dir.mkdirs()
        File(dir, "translation-system.txt").writeText(system.content)
        File(dir, "translation-output.txt").writeText(text)
    }

    @Test
    fun assembledResearchPromptHasToolsAndSecurity() = runTest(timeout = 30.seconds) {
        // 资料整理助手：装配含工具 fragment（web_search/read_url 协作）+ 反注入条款 + 预算变量渲染。
        val system = PromptAssembler(dev.aiharness.agent.SearchBudget()).assemble(AssistantPresets.RESEARCH)
        assertEquals(Role.SYSTEM, system.role)
        assertTrue(system.content.contains("web_search"))
        assertTrue(system.content.contains("read_url"))
        assertTrue(system.content.contains("安全条款"))
        assertTrue(system.content.contains("搜索剩余"))
        assertTrue(!system.content.contains("{{tool_budget}}"), "变量应已渲染")
        File("build/assistant-e2e").mkdirs()
        File("build/assistant-e2e/research-system.txt").writeText(system.content)
    }
}