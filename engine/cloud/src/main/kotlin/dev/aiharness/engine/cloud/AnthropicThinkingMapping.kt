package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ThinkingLevel

/**
 * Anthropic 思考形态（04 分册 §5、05 分册 §2.2/§2.3）。
 *
 * Anthropic 有两代思考控制，必须按模型家族分流，官方建议**不要**做 budget↔effort 数值换算：
 * - [ADAPTIVE]：新家族（Opus 4.7+/5、Sonnet 5/5.5、Haiku 5.5、MiniMax M3 等），
 *   `thinking:{type:"adaptive"}` + `output_config.effort`；这些模型对 `type:"enabled"` 直接 400。
 * - [BUDGET]：旧家族（Opus 4.5/4.6 及更早、Sonnet 4.x、Haiku 4.5），
 *   `thinking:{type:"enabled",budget_tokens:N}`；硬约束 budget≥1024 且 < max_tokens。
 * - [NONE]：不支持思考的模型，剥离 thinking 参数。
 *
 * 本批（M1 最小真实适配器）按配置显式选形态；unknown→adaptive→budget→none 的 400 撞墙
 * 自动探测与能力档案回写属 M1 后续（05 分册 §3），缺口记录在交付报告（与 OpenAI 批同口径）。
 */
enum class AnthropicThinkingForm { ADAPTIVE, BUDGET, NONE }

/**
 * 一个档位的思考装配计划。[thinkingOn] 为真时适配器须剥离 temperature/top_p/top_k
 * （Anthropic 硬约束：思考开启时温度必须为 1 或不传，top_p/top_k 禁用，否则 400）。
 */
sealed interface AnthropicThinkingPlan {
    val thinkingOn: Boolean

    /** 不传 thinking 字段（旧家族 off / 不支持思考）。 */
    data object Omitted : AnthropicThinkingPlan {
        override val thinkingOn: Boolean = false
    }

    /** thinking:{type:"disabled"}（新家族 off，仅部分模型接受）。 */
    data object Disabled : AnthropicThinkingPlan {
        override val thinkingOn: Boolean = false
    }

    /** thinking:{type:"adaptive"} + output_config.effort=[effort]。 */
    data class Adaptive(val effort: String) : AnthropicThinkingPlan {
        override val thinkingOn: Boolean = true
    }

    /** thinking:{type:"enabled",budget_tokens=[budgetTokens]}。 */
    data class Budget(val budgetTokens: Int) : AnthropicThinkingPlan {
        override val thinkingOn: Boolean = true
    }
}

/**
 * 思考强度六档 → Anthropic 思考计划映射（05 分册 §2.2 新家族 / §2.3 旧家族）。
 *
 * 与 OpenAI 的 [ThinkingMapper] 分开：Anthropic 需要形态 + budget/effort + 温度约束 +
 * max_tokens 联动的 richer 结构，不复用 EffortMapping 的单一字符串形态。
 */
object AnthropicThinkingMapper {

    fun plan(level: ThinkingLevel, form: AnthropicThinkingForm): AnthropicThinkingPlan = when (form) {
        AnthropicThinkingForm.NONE -> AnthropicThinkingPlan.Omitted
        AnthropicThinkingForm.ADAPTIVE -> when (level) {
            ThinkingLevel.DEFAULT -> AnthropicThinkingPlan.Omitted
        ThinkingLevel.OFF -> AnthropicThinkingPlan.Disabled
            ThinkingLevel.LOW -> AnthropicThinkingPlan.Adaptive("low")
            ThinkingLevel.MEDIUM -> AnthropicThinkingPlan.Adaptive("medium")
            ThinkingLevel.HIGH -> AnthropicThinkingPlan.Adaptive("high")
            ThinkingLevel.VERY_HIGH -> AnthropicThinkingPlan.Adaptive("xhigh")
            ThinkingLevel.MAX -> AnthropicThinkingPlan.Adaptive("max")
        }
        AnthropicThinkingForm.BUDGET -> when (level) {
            ThinkingLevel.DEFAULT -> AnthropicThinkingPlan.Omitted
            ThinkingLevel.OFF -> AnthropicThinkingPlan.Omitted
            ThinkingLevel.LOW -> AnthropicThinkingPlan.Budget(4096)
            ThinkingLevel.MEDIUM -> AnthropicThinkingPlan.Budget(8192)
            ThinkingLevel.HIGH -> AnthropicThinkingPlan.Budget(16384)
            ThinkingLevel.VERY_HIGH -> AnthropicThinkingPlan.Budget(24576)
            ThinkingLevel.MAX -> AnthropicThinkingPlan.Budget(32000)
        }
    }

    /**
     * budget 形态硬约束：budget_tokens 必须 < max_tokens（04 分册 §5.1）。
     * 思考 token 计入 max_tokens，设太小会 stop_reason=max_tokens 且无正文。
     * 不足时抬高 max_tokens 预留正文额度（budget + 1024），与计划书 §4.3 预算联动一致。
     * 非 budget 形态原样返回。
     */
    fun effectiveMaxTokens(requested: Int, plan: AnthropicThinkingPlan): Int =
        if (plan is AnthropicThinkingPlan.Budget) maxOf(requested, plan.budgetTokens + 1024) else requested
}