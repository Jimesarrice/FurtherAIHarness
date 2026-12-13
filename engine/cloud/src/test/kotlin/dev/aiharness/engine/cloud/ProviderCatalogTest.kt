package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.CapabilitySource
import dev.aiharness.core.engine.ThinkingForm
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 内置供应商目录 + 能力猜测 + baseUrl 歧义归一（计划书 §4.1，纯函数离线测）。
 */
class ProviderCatalogTest {

    // ── 内置目录主机匹配 ────────────────────────────────────────────────────

    @Test
    fun matchKnownProviders() {
        assertEquals("openai", ProviderCatalog.matchProvider("https://api.openai.com/v1")?.id)
        assertEquals("anthropic", ProviderCatalog.matchProvider("https://api.anthropic.com/v1")?.id)
        assertEquals("deepseek", ProviderCatalog.matchProvider("https://api.deepseek.com/v1")?.id)
        assertEquals("dashscope", ProviderCatalog.matchProvider("https://dashscope.aliyuncs.com/compatible-mode/v1")?.id)
        assertEquals("zhipu", ProviderCatalog.matchProvider("https://open.bigmodel.cn/api/paas/v4")?.id)
        assertEquals("openrouter", ProviderCatalog.matchProvider("https://openrouter.ai/api/v1")?.id)
    }

    @Test
    fun matchLocalOllamaByPort() {
        assertEquals("ollama", ProviderCatalog.matchProvider("http://127.0.0.1:11434/v1")?.id)
        assertEquals("ollama", ProviderCatalog.matchProvider("http://192.168.1.2:11434/v1")?.id)
    }

    @Test
    fun matchUnknownReturnsNull() {
        assertNull(ProviderCatalog.matchProvider("https://my-private-gateway.example.com/v1"))
        assertNull(ProviderCatalog.matchProvider("not a url"))
    }

    @Test
    fun protocolFromRule() {
        assertEquals(ProviderProtocol.OPENAI, ProviderCatalog.matchProvider("https://api.openai.com/v1")?.protocol)
        assertEquals(ProviderProtocol.ANTHROPIC, ProviderCatalog.matchProvider("https://api.anthropic.com/v1")?.protocol)
        assertEquals(ProviderProtocol.ANTHROPIC, ProviderCatalog.matchProvider("https://api.minimax.chat/v1")?.protocol)
    }

    // ── 零网络候选 ──────────────────────────────────────────────────────────

    @Test
    fun catalogCandidatesForKnown() {
        assertTrue(ProviderCatalog.catalogCandidates("https://api.openai.com/v1").isNotEmpty())
        assertTrue(ProviderCatalog.catalogCandidates("https://api.anthropic.com/v1").isNotEmpty())
        assertTrue(ProviderCatalog.catalogCandidates("https://api.deepseek.com/v1").contains("deepseek-flash"))
    }

    @Test
    fun catalogCandidatesEmptyForUnknownOrOllama() {
        assertTrue(ProviderCatalog.catalogCandidates("https://unknown.example.com/v1").isEmpty())
        // Ollama 模型因人而异，无静态候选（须实时拉取）
        assertTrue(ProviderCatalog.catalogCandidates("http://127.0.0.1:11434/v1").isEmpty())
    }

    // ── 能力档案初始猜测 ────────────────────────────────────────────────────

    @Test
    fun guessGpt5() {
        val c = ProviderCatalog.guessCapabilities("gpt-5.5")
        assertEquals(400_000, c.contextWindow)
        assertTrue(c.vision)
        assertTrue(c.tools)
        assertEquals(ThinkingForm.EFFORT, c.thinking.form)
        assertTrue(c.thinking.supported)
        assertEquals(CapabilitySource.BUILTIN_RULE, c.source)
    }

    @Test
    fun guessClaudeAdaptive() {
        val c = ProviderCatalog.guessCapabilities("claude-opus-4-6")
        assertEquals(200_000, c.contextWindow)
        assertTrue(c.vision)
        assertEquals(ThinkingForm.ADAPTIVE_EFFORT, c.thinking.form)
    }

    @Test
    fun guessQwenVlBudget() {
        val c = ProviderCatalog.guessCapabilities("qwen-vl-max")
        assertTrue(c.vision)
        assertEquals(ThinkingForm.BUDGET, c.thinking.form)
        assertEquals(1024, c.thinking.budgetMinTokens)
        assertTrue(c.thinking.budgetMaxTokens!! > c.thinking.budgetMinTokens!!)
    }

    @Test
    fun guessDeepseekReasonerFixed() {
        val c = ProviderCatalog.guessCapabilities("deepseek-reasoner")
        assertEquals(ThinkingForm.FIXED, c.thinking.form)
        assertTrue(c.thinking.supported)
        assertFalse(c.tools)
    }

    @Test
    fun guessGlmSwitch() {
        val c = ProviderCatalog.guessCapabilities("glm-5")
        assertEquals(ThinkingForm.SWITCH, c.thinking.form)
        assertTrue(c.thinking.supports(dev.aiharness.core.engine.ThinkingLevel.OFF))
        assertFalse(c.thinking.supports(dev.aiharness.core.engine.ThinkingLevel.MAX))
    }

    @Test
    fun guessGeminiMultimodal() {
        val c = ProviderCatalog.guessCapabilities("gemini-3-pro")
        assertTrue(c.vision)
        assertTrue(c.audioIn)
        assertTrue(c.fileIn)
        assertEquals(1_000_000, c.contextWindow)
    }

    @Test
    fun guessUnknownConservative() {
        val c = ProviderCatalog.guessCapabilities("totally-unknown-model-xyz")
        assertNull(c.contextWindow)
        assertNull(c.maxOutput)
        assertFalse(c.vision)
        assertFalse(c.tools)
        assertEquals(ThinkingForm.NONE, c.thinking.form)
        assertFalse(c.thinking.supported)
        assertEquals(CapabilitySource.BUILTIN_RULE, c.source)
    }

    @Test
    fun guessCaseInsensitive() {
        assertEquals(ProviderCatalog.guessCapabilities("GPT-5.5"), ProviderCatalog.guessCapabilities("gpt-5.5"))
    }

    // ── baseUrl 歧义归一 ────────────────────────────────────────────────────

    @Test
    fun normalizeAddsSchemeAndTrimsSlash() {
        assertEquals("https://api.openai.com/v1", BaseUrlNormalizer.normalize("api.openai.com/v1/"))
        assertEquals("https://x.com/v1", BaseUrlNormalizer.normalize("  https://x.com/v1/  "))
        assertEquals("http://127.0.0.1:11434/v1", BaseUrlNormalizer.normalize("http://127.0.0.1:11434/v1"))
        assertEquals("", BaseUrlNormalizer.normalize("   "))
    }

    @Test
    fun alternateTogglesV1() {
        assertEquals("https://api.openai.com", BaseUrlNormalizer.alternate("https://api.openai.com/v1"))
        assertEquals("https://api.openai.com/v1", BaseUrlNormalizer.alternate("https://api.openai.com"))
        // 仅 toggle /v1：/v4 等不动（追加 /v1 作为另一候选）
        assertEquals("https://open.bigmodel.cn/api/paas/v4/v1", BaseUrlNormalizer.alternate("https://open.bigmodel.cn/api/paas/v4"))
    }

    @Test
    fun candidatesDedupAndOrder() {
        assertEquals(listOf("https://x.com/v1", "https://x.com"), BaseUrlNormalizer.candidates("https://x.com/v1"))
        assertEquals(listOf("https://x.com", "https://x.com/v1"), BaseUrlNormalizer.candidates("https://x.com"))
        assertTrue(BaseUrlNormalizer.candidates("").isEmpty())
    }
}