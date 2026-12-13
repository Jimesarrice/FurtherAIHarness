package dev.aiharness.core.context

import kotlin.math.floor
import kotlin.math.max

/**
 * 上下文预算分配（计划书 §4.4、07 分册 §1.2，每次请求前）。
 *
 * ```
 * 总预算   = min(模型上下文窗口, 用户自定义上限)
 * 预留输出 = max_tokens（含思考预留，05 分册 §4）
 * 固定开销 = system prompt + tools schema + 多模态附件 token
 * 历史预算 = 总预算 − 预留输出 − 固定开销 − 安全余量(5%)
 * ```
 *
 * 纯函数。历史预算钳制 ≥0（预留/固定开销超总预算时不为负，上层据此判定无法容纳）。
 * 超预算处理顺序（07 分册 §1.2）：工具结果截断/落盘 → 旧消息摘要压缩 → 最旧轮次滑出（保系统级事实）。
 */
data class BudgetInput(
    /** 模型上下文窗口（token）；null=未知。 */
    val contextWindow: Long? = null,
    /** 用户自定义上限（token）；null=未设。 */
    val userLimit: Long? = null,
    /** 预留输出（含思考），即 max_tokens。 */
    val reservedOutput: Long,
    val systemTokens: Long = 0,
    val toolsTokens: Long = 0,
    val attachmentTokens: Long = 0,
    /** 安全余量比例（默认 5%）。 */
    val safetyMarginRatio: Double = 0.05,
)

/** 预算分配结果。 */
data class ContextBudget(
    val totalBudget: Long,
    val fixedOverhead: Long,
    val safetyMargin: Long,
    val historyBudget: Long,
) {
    /** 历史预算是否已无法容纳任何历史（预留+固定+余量 ≥ 总预算）。 */
    val exhausted: Boolean get() = historyBudget <= 0
}

object ContextBudgetCalculator {

    /** 总预算 = min(模型窗口, 用户上限)，null 处理同 ModelCapabilities.effectiveContextLimit。 */
    fun effectiveLimit(contextWindow: Long?, userLimit: Long?): Long? = when {
        contextWindow != null && userLimit != null -> minOf(contextWindow, userLimit)
        contextWindow != null -> contextWindow
        else -> userLimit
    }

    fun compute(input: BudgetInput): ContextBudget {
        val total = effectiveLimit(input.contextWindow, input.userLimit) ?: 0L
        val fixed = max(0, input.systemTokens) + max(0, input.toolsTokens) + max(0, input.attachmentTokens)
        val margin = floor(total * input.safetyMarginRatio).toLong()
        val history = max(0L, total - max(0, input.reservedOutput) - fixed - margin)
        return ContextBudget(totalBudget = total, fixedOverhead = fixed, safetyMargin = margin, historyBudget = history)
    }
}