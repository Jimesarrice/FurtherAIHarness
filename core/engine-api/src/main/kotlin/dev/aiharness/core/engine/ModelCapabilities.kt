package dev.aiharness.core.engine

/**
 * 模型能力档案（计划书 §4.1、05 分册 §3）。
 *
 * `/v1/models` 端点**不返回**上下文窗口/模态/思考能力等元数据（03 分册 §1.1），
 * 故拉取列表后由用户勾选添加，能力先按**内置规则表猜测**（[CapabilitySource.BUILTIN_RULE]），
 * 探测可收敛（[CapabilitySource.PROBED]），用户可手工修正一切（[CapabilitySource.USER_MANUAL]）。
 *
 * 本类型是领域契约（core/engine-api），供 agent/core-context/feature-providers 消费，
 * 不依赖具体适配器。思考形态 [ThinkingForm] 是「模型支持什么」的能力描述（六形态，跨供应商），
 * 区别于适配器配置侧的 AnthropicThinkingForm（「本次请求怎么发」）——两层各自稳定。
 */

/** 思考能力形态（05 分册 §3）。 */
enum class ThinkingForm {
    /** 顶层 effort 字符串（OpenAI reasoning_effort / DeepSeek / Doubao 等）。 */
    EFFORT,

    /** token 预算（Anthropic 旧家族 budget_tokens / Qwen thinking_budget）。 */
    BUDGET,

    /** 新家族 adaptive + output_config.effort（Anthropic Opus 4.7+/Sonnet 5、MiniMax M3）。 */
    ADAPTIVE_EFFORT,

    /** 布尔开关（智谱 GLM thinking:{type:enabled} / Qwen enable_thinking）。 */
    SWITCH,

    /** 固定思考、不可调（部分 reasoner 模型自动思考）。 */
    FIXED,

    /** 不支持思考。 */
    NONE,
}

/** 能力来源（决定 UI 是否标「未确认」）。 */
enum class CapabilitySource {
    /** 内置规则表猜测（模型 ID 前缀 × 供应商）。 */
    BUILTIN_RULE,

    /** 最小探测请求收敛（P1，按 400 信息收敛支持集）。 */
    PROBED,

    /** 用户手工修正（覆盖一切探测/规则结果）。 */
    USER_MANUAL,
}

/**
 * 思考能力规格。
 * @property levels 支持的档位（探测+手工修正）；空表示未确认。
 * @property budgetMinTokens/budgetMaxTokens budget 形态的预算区间（其余形态为 null）。
 * @property defaultLevel 全局默认档位（05 分册 §1 标 ★ MEDIUM）。
 */
data class ThinkingSpec(
    val form: ThinkingForm = ThinkingForm.NONE,
    val levels: List<ThinkingLevel> = emptyList(),
    val budgetMinTokens: Long? = null,
    val budgetMaxTokens: Long? = null,
    val defaultLevel: ThinkingLevel = ThinkingLevel.MEDIUM,
) {
    /** 是否支持思考（form 非 NONE 且档位非空，或 FIXED）。 */
    val supported: Boolean
        get() = form != ThinkingForm.NONE && (form == ThinkingForm.FIXED || levels.isNotEmpty())

    /** 某档位是否被支持（FIXED 恒真；其余看 levels）。 */
    fun supports(level: ThinkingLevel): Boolean = when (form) {
        ThinkingForm.NONE -> false
        ThinkingForm.FIXED -> true
        else -> level in levels
    }
}

/**
 * 模型能力档案。所有字段允许用户手工修正（[applyOverride]）。
 * @property contextWindow 模型上下文窗口（token）；null=未知（由用户上限承担）。
 * @property maxOutput 最大输出（token）；null=未知。
 */
data class ModelCapabilities(
    val contextWindow: Long? = null,
    val maxOutput: Long? = null,
    val vision: Boolean = false,
    val audioIn: Boolean = false,
    val fileIn: Boolean = false,
    val tools: Boolean = false,
    val thinking: ThinkingSpec = ThinkingSpec(),
    val source: CapabilitySource = CapabilitySource.BUILTIN_RULE,
) {
    /**
     * 手工修正合并：patch 中非 null 字段覆盖本档案，source 升 [CapabilitySource.USER_MANUAL]。
     * 用户覆盖一切探测/规则结果（05 分册 §3 第 4 点）。thinking 整体替换（非字段级合并）。
     */
    fun applyOverride(patch: ModelCapabilitiesPatch): ModelCapabilities = copy(
        contextWindow = patch.contextWindow ?: contextWindow,
        maxOutput = patch.maxOutput ?: maxOutput,
        vision = patch.vision ?: vision,
        audioIn = patch.audioIn ?: audioIn,
        fileIn = patch.fileIn ?: fileIn,
        tools = patch.tools ?: tools,
        thinking = patch.thinking ?: thinking,
        source = CapabilitySource.USER_MANUAL,
    )

    /**
     * 有效上下文上限：min(模型窗口, 用户上限)（计划书 §4.4 预算分配）。
     * 模型窗口未知时取用户上限；两者皆 null 时返回 null（调用方兜底）。
     */
    fun effectiveContextLimit(userLimit: Long?): Long? = when {
        contextWindow != null && userLimit != null -> minOf(contextWindow, userLimit)
        contextWindow != null -> contextWindow
        else -> userLimit
    }
}

/** 手工修正补丁：全 null 字段，非 null 才覆盖（[ModelCapabilities.applyOverride]）。 */
data class ModelCapabilitiesPatch(
    val contextWindow: Long? = null,
    val maxOutput: Long? = null,
    val vision: Boolean? = null,
    val audioIn: Boolean? = null,
    val fileIn: Boolean? = null,
    val tools: Boolean? = null,
    val thinking: ThinkingSpec? = null,
)