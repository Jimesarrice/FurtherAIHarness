package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.CapabilitySource
import dev.aiharness.core.engine.ModelCapabilities
import dev.aiharness.core.engine.ThinkingForm
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.ThinkingSpec
import java.net.URI

/**
 * 供应商管理核心层（计划书 §4.1，R4/R5 的非 UI 部分）。
 *
 * 三块职责：
 * 1. **内置供应商目录**（[ProviderCatalog]，约 20 家 baseUrl 规则表，03 分册 §7 + 05 分册 §2）：
 *    命中→自动定协议/默认思考形态/零网络候选模型；
 * 2. **能力档案初始猜测**（[ProviderCatalog.guessCapabilities]，模型 ID 前缀 × 供应商）：
 *    `/v1/models` 不返回能力元数据（03 分册 §1.1），先按规则猜，source=BUILTIN_RULE，用户可手工修正；
 * 3. **baseUrl 歧义处理**（[BaseUrlNormalizer]）：提示填到 /v1，失败自动补/去 /v1 重试一次（03 分册 §1）。
 *
 * 猜测值是**近似初始值**（非权威），全部允许用户覆盖（05 分册 §3 第 4 点）；
 * 未命中规则→保守默认（contextWindow=null、thinking NONE），不臆造能力。
 */

/** 供应商协议（决定模型发现/聊天的认证与端点形态）。 */
enum class ProviderProtocol { OPENAI, ANTHROPIC, GEMINI }

/**
 * 一条内置供应商规则。
 * @property hostKeys 主机匹配键（含端口），任一为 normalized host 的子串即命中；具体规则排在通用前。
 * @property staticModels 零网络候选模型 ID（指示性，网络可用时仍以实时拉取为准）。
 */
data class ProviderRule(
    val id: String,
    val displayName: String,
    val hostKeys: List<String>,
    val baseUrl: String,
    val protocol: ProviderProtocol,
    val defaultThinkingForm: ThinkingForm,
    val staticModels: List<String> = emptyList(),
)

object ProviderCatalog {

    /** 内置目录（顺序敏感：具体 host 在前，通用网关在后）。 */
    val rules: List<ProviderRule> = listOf(
        ProviderRule("openai", "OpenAI", listOf("api.openai.com"), "https://api.openai.com/v1", ProviderProtocol.OPENAI, ThinkingForm.EFFORT, listOf("gpt-5.5", "gpt-5-mini", "o4-mini")),
        ProviderRule("anthropic", "Anthropic", listOf("api.anthropic.com"), "https://api.anthropic.com/v1", ProviderProtocol.ANTHROPIC, ThinkingForm.ADAPTIVE_EFFORT, listOf("claude-opus-4-6", "claude-sonnet-4-6", "claude-haiku-4-5")),
        ProviderRule("deepseek", "DeepSeek", listOf("api.deepseek.com"), "https://api.deepseek.com/v1", ProviderProtocol.OPENAI, ThinkingForm.EFFORT, ProviderPresets.byId("deepseek")!!.modelIds),
        ProviderRule("qianwen", "通义千问", listOf("maas.qianwenaiapi.com"), "https://maas.qianwenaiapi.com/compatible-mode/v1", ProviderProtocol.OPENAI, ThinkingForm.BUDGET, listOf("qwen4-max", "qwen3.7-plus")),
        ProviderRule("huawei", "华为云 MaaS", listOf("api.modelarts-maas.com"), "https://api.modelarts-maas.com/openai/v1", ProviderProtocol.OPENAI, ThinkingForm.SWITCH, listOf("glm-5.3")),
        ProviderRule("dashscope", "阿里 DashScope", listOf("dashscope.aliyuncs.com"), "https://dashscope.aliyuncs.com/compatible-mode/v1", ProviderProtocol.OPENAI, ThinkingForm.BUDGET, listOf("qwen-plus", "qwen-max", "qwen-vl-max")),
        ProviderRule("zhipu", "智谱 GLM", listOf("open.bigmodel.cn"), "https://open.bigmodel.cn/api/paas/v4", ProviderProtocol.OPENAI, ThinkingForm.SWITCH, ProviderPresets.byId("zhipu")!!.modelIds),
        ProviderRule("moonshot", "Moonshot Kimi", listOf("api.moonshot.cn"), "https://api.moonshot.cn/v1", ProviderProtocol.OPENAI, ThinkingForm.EFFORT, ProviderPresets.byId("kimi")!!.modelIds),
        ProviderRule("doubao", "火山方舟 Doubao", listOf("ark.cn-beijing.volces.com"), "https://ark.cn-beijing.volces.com/api/v3", ProviderProtocol.OPENAI, ThinkingForm.EFFORT, ProviderPresets.byId("ark")!!.modelIds),
        ProviderRule("minimax", "MiniMax", listOf("api.minimax.chat", "api.minimaxi.com"), "https://api.minimax.chat/v1", ProviderProtocol.ANTHROPIC, ThinkingForm.ADAPTIVE_EFFORT, listOf("minimax-m3", "abab7")),
        ProviderRule("openrouter", "OpenRouter", listOf("openrouter.ai"), "https://openrouter.ai/api/v1", ProviderProtocol.OPENAI, ThinkingForm.EFFORT),
        ProviderRule("siliconflow", "硅基流动 SiliconFlow", listOf("api.siliconflow.cn"), "https://api.siliconflow.cn/v1", ProviderProtocol.OPENAI, ThinkingForm.EFFORT),
        ProviderPresets.byId("gemini")!!.let { gemini ->
            ProviderRule(gemini.id, gemini.displayName, listOf("generativelanguage.googleapis.com"),
                gemini.baseUrl, gemini.protocol, ThinkingForm.EFFORT, gemini.modelIds)
        },
        ProviderRule("together", "Together", listOf("api.together.xyz"), "https://api.together.xyz/v1", ProviderProtocol.OPENAI, ThinkingForm.EFFORT),
        ProviderRule("groq", "Groq", listOf("api.groq.com"), "https://api.groq.com/openai/v1", ProviderProtocol.OPENAI, ThinkingForm.NONE),
        ProviderRule("mistral", "Mistral", listOf("api.mistral.ai"), "https://api.mistral.ai/v1", ProviderProtocol.OPENAI, ThinkingForm.NONE),
        ProviderRule("fireworks", "Fireworks", listOf("api.fireworks.ai"), "https://api.fireworks.ai/inference/v1", ProviderProtocol.OPENAI, ThinkingForm.EFFORT),
        ProviderRule("stepfun", "阶跃 StepFun", listOf("api.stepfun.com"), "https://api.stepfun.com/v1", ProviderProtocol.OPENAI, ThinkingForm.EFFORT),
        ProviderRule("yi", "零一万物 Yi", listOf("api.lingyiwanwu.com"), "https://api.lingyiwanwu.com/v1", ProviderProtocol.OPENAI, ThinkingForm.NONE),
        ProviderRule("baichuan", "百川 Baichuan", listOf("api.baichuan-ai.com"), "https://api.baichuan-ai.com/v1", ProviderProtocol.OPENAI, ThinkingForm.NONE),
        ProviderRule("ollama", "本地 Ollama", listOf(":11434", "ollama"), "http://127.0.0.1:11434/v1", ProviderProtocol.OPENAI, ThinkingForm.EFFORT),
        // 通用自建/网关兜底（one-api/new-api/LiteLLM/vLLM/llama-server）：host 不匹配上面任何具体规则时由用户指定协议。
        ProviderRule("generic", "自定义/网关", emptyList(), "", ProviderProtocol.OPENAI, ThinkingForm.NONE),
    )

    /** 按 baseUrl 主机命中内置规则；未命中返回 null（调用方按用户指定协议或 generic 兜底）。 */
    fun matchProvider(baseUrl: String): ProviderRule? {
        val host = hostOf(baseUrl) ?: return null
        val rule = rules.firstOrNull { rule -> rule.hostKeys.any { it.isNotEmpty() && host.contains(it) } }
        if (rule?.protocol != ProviderProtocol.GEMINI) return rule
        if (host.substringBefore(':') != rule.hostKeys.single()) return null
        val path = URI(baseUrl.trim()).path.trimEnd('/')
        return if (path.endsWith("/openai")) rule.copy(baseUrl = rule.baseUrl + "/openai", protocol = ProviderProtocol.OPENAI)
        else rule
    }

    /** 零网络候选模型 ID（内置目录命中且有 staticModels 时）。 */
    fun catalogCandidates(baseUrl: String): List<String> = ProviderPresets.all
        .firstOrNull { BaseUrlNormalizer.normalize(it.baseUrl) == BaseUrlNormalizer.normalize(baseUrl) }
        ?.modelIds ?: matchProvider(baseUrl)?.staticModels ?: emptyList()

    private fun hostOf(baseUrl: String): String? = try {
        val u = URI(baseUrl.trim())
        val h = u.host ?: return null
        if (u.port > 0) "$h:${u.port}".lowercase() else h.lowercase()
    } catch (_: Exception) {
        null
    }

    // ── 能力档案初始猜测（模型 ID 前缀 × 供应商）─────────────────────────────

    private val allLevels = listOf(
        ThinkingLevel.OFF, ThinkingLevel.LOW, ThinkingLevel.MEDIUM,
        ThinkingLevel.HIGH, ThinkingLevel.VERY_HIGH, ThinkingLevel.MAX,
    )

    /**
     * 按模型 ID（小写子串匹配）猜测能力档案，source=BUILTIN_RULE。
     * 未命中→保守默认（窗口未知、不臆造 vision/tools/思考）。providerId 可选，用于同名模型跨供应商区分。
     * 猜测值为近似初始值，用户可手工修正（[ModelCapabilities.applyOverride]）。
     */
    fun guessCapabilities(modelId: String, providerId: String? = null): ModelCapabilities {
        val id = modelId.lowercase()
        return when {
            // OpenAI GPT / o 系列
            id.startsWith("gpt-5") || id.startsWith("gpt-4o") || id.startsWith("chatgpt") ->
                caps(contextWindow = 400_000, maxOutput = 128_000, vision = true, fileIn = true, tools = true, thinking = effort(allLevels))
            id.startsWith("o3") || id.startsWith("o4") || id.startsWith("o1") ->
                caps(contextWindow = 200_000, maxOutput = 100_000, vision = true, tools = true, thinking = ThinkingSpec(ThinkingForm.FIXED))
            id.startsWith("gpt-4") || id.startsWith("gpt-3.5") ->
                caps(contextWindow = 128_000, maxOutput = 16_384, vision = id.contains("vision") || id.contains("4o"), tools = true, thinking = none())
            // Anthropic Claude
            id.startsWith("claude") ->
                caps(contextWindow = 200_000, maxOutput = 64_000, vision = true, fileIn = true, tools = true, thinking = adaptive(allLevels))
            // Google Gemini
            id.startsWith("gemini") ->
                caps(contextWindow = 1_000_000, maxOutput = 65_536, vision = true, audioIn = true, fileIn = true, tools = true, thinking = effort(allLevels))
            // 阿里 Qwen（含 VL）
            id.startsWith("qwen") ->
                caps(contextWindow = 131_072, maxOutput = 32_768, vision = id.contains("vl") || id.contains("omni"), audioIn = id.contains("omni") || id.contains("audio"), tools = true, thinking = budget(allLevels, 1024, 38_912))
            // DeepSeek
            id.startsWith("deepseek-reasoner") || id.startsWith("deepseek-r1") ->
                caps(contextWindow = 65_536, maxOutput = 8_192, tools = false, thinking = ThinkingSpec(ThinkingForm.FIXED))
            id.startsWith("deepseek") ->
                caps(contextWindow = 65_536, maxOutput = 8_192, tools = true, thinking = effort(listOf(ThinkingLevel.OFF, ThinkingLevel.HIGH, ThinkingLevel.MAX)))
            // Current standard GLM/Kimi APIs require always-on reasoning with exactly three effort levels.
            id.startsWith("glm-5.3") ->
                caps(tools = true, thinking = ThinkingSpec(ThinkingForm.EFFORT,
                    listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX), defaultLevel = ThinkingLevel.HIGH))
            id.startsWith("kimi-k3") ->
                caps(contextWindow = 1_000_000, vision = true, tools = true,
                    thinking = ThinkingSpec(ThinkingForm.EFFORT,
                        listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX), defaultLevel = ThinkingLevel.HIGH))
            // 智谱 GLM
            id.startsWith("glm") ->
                caps(contextWindow = 128_000, maxOutput = 32_768, vision = id.contains("v"), tools = true, thinking = ThinkingSpec(ThinkingForm.SWITCH, listOf(ThinkingLevel.OFF, ThinkingLevel.MEDIUM)))
            // Moonshot Kimi
            id.startsWith("kimi") || id.startsWith("moonshot") ->
                caps(contextWindow = 131_072, maxOutput = 32_768, vision = id.contains("vision"), tools = true, thinking = effort(allLevels))
            // 火山 Doubao
            id.startsWith("doubao") ->
                caps(contextWindow = 128_000, maxOutput = 32_768, vision = id.contains("vision") || id.contains("seed"), tools = true, thinking = effort(allLevels))
            // MiniMax
            id.startsWith("minimax") || id.startsWith("abab") ->
                caps(contextWindow = 1_000_000, maxOutput = 32_768, tools = true, thinking = adaptive(allLevels))
            // 开源常见
            id.startsWith("llama") ->
                caps(contextWindow = 131_072, maxOutput = 8_192, tools = true, thinking = none())
            id.startsWith("mistral") || id.startsWith("mixtral") || id.startsWith("ministral") ->
                caps(contextWindow = 131_072, maxOutput = 8_192, tools = true, thinking = none())
            id.startsWith("grok") ->
                caps(contextWindow = 131_072, maxOutput = 16_384, vision = true, tools = true, thinking = effort(allLevels))
            // 未命中：保守默认，不臆造能力
            else -> caps()
        }
    }

    private fun caps(
        contextWindow: Long? = null,
        maxOutput: Long? = null,
        vision: Boolean = false,
        audioIn: Boolean = false,
        fileIn: Boolean = false,
        tools: Boolean = false,
        thinking: ThinkingSpec = none(),
    ) = ModelCapabilities(contextWindow, maxOutput, vision, audioIn, fileIn, tools, thinking, CapabilitySource.BUILTIN_RULE)

    private fun none() = ThinkingSpec(ThinkingForm.NONE)
    private fun effort(levels: List<ThinkingLevel>) = ThinkingSpec(ThinkingForm.EFFORT, levels)
    private fun adaptive(levels: List<ThinkingLevel>) = ThinkingSpec(ThinkingForm.ADAPTIVE_EFFORT, levels)
    private fun budget(levels: List<ThinkingLevel>, min: Long, max: Long) = ThinkingSpec(ThinkingForm.BUDGET, levels, min, max)
}

/**
 * baseUrl 歧义处理（03 分册 §1）：建议填到 /v1，失败自动补/去 /v1 重试一次。
 * 纯字符串函数，不发网络。
 */
object BaseUrlNormalizer {

    /** 归一：去首尾空白、补 https:// 缺省 scheme、去尾斜杠。非法（空）返回空串。 */
    fun normalize(baseUrl: String): String {
        var s = baseUrl.trim()
        if (s.isEmpty()) return ""
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://$s"
        return s.trimEnd('/')
    }

    /** /v1 歧义的另一个候选：以 /v1 结尾→去掉；否则→补 /v1。仅 toggle /v1（/v4、/api/v3 等不动）。 */
    fun alternate(baseUrl: String): String {
        val s = normalize(baseUrl)
        if (s.isEmpty()) return ""
        return if (s.endsWith("/v1")) s.removeSuffix("/v1") else "$s/v1"
    }

    /** 发现重试候选序列：先归一本址，再 /v1 歧义另一形态（去重）。 */
    fun candidates(baseUrl: String): List<String> {
        val n = normalize(baseUrl)
        if (n.isEmpty()) return emptyList()
        val alt = alternate(n)
        return if (alt == n) listOf(n) else listOf(n, alt)
    }
}