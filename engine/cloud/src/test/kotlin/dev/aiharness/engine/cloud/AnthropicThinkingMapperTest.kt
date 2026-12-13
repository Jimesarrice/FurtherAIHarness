package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ThinkingLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 思考强度六档 × 三形态映射 + max_tokens 联动（05 分册 §2.2/§2.3，离线纯函数）。
 * 与 OpenAI 的 [ThinkingMapperTest] 分开：Anthropic 需形态分流 + budget 硬约束。
 */
class AnthropicThinkingMapperTest {

    private fun plan(level: ThinkingLevel, form: AnthropicThinkingForm) =
        AnthropicThinkingMapper.plan(level, form)

    // ── 新家族 adaptive：off→disabled，其余→effort 字符串 ──────────────────────

    @Test
    fun adaptiveSixLevels() {
        assertEquals(AnthropicThinkingPlan.Disabled, plan(ThinkingLevel.OFF, AnthropicThinkingForm.ADAPTIVE))
        assertEquals(AnthropicThinkingPlan.Adaptive("low"), plan(ThinkingLevel.LOW, AnthropicThinkingForm.ADAPTIVE))
        assertEquals(AnthropicThinkingPlan.Adaptive("medium"), plan(ThinkingLevel.MEDIUM, AnthropicThinkingForm.ADAPTIVE))
        assertEquals(AnthropicThinkingPlan.Adaptive("high"), plan(ThinkingLevel.HIGH, AnthropicThinkingForm.ADAPTIVE))
        assertEquals(AnthropicThinkingPlan.Adaptive("xhigh"), plan(ThinkingLevel.VERY_HIGH, AnthropicThinkingForm.ADAPTIVE))
        assertEquals(AnthropicThinkingPlan.Adaptive("max"), plan(ThinkingLevel.MAX, AnthropicThinkingForm.ADAPTIVE))
    }

    // ── 旧家族 budget：off→omitted，其余→budget_tokens 五档 ────────────────────

    @Test
    fun budgetSixLevels() {
        assertEquals(AnthropicThinkingPlan.Omitted, plan(ThinkingLevel.OFF, AnthropicThinkingForm.BUDGET))
        assertEquals(AnthropicThinkingPlan.Budget(4096), plan(ThinkingLevel.LOW, AnthropicThinkingForm.BUDGET))
        assertEquals(AnthropicThinkingPlan.Budget(8192), plan(ThinkingLevel.MEDIUM, AnthropicThinkingForm.BUDGET))
        assertEquals(AnthropicThinkingPlan.Budget(16384), plan(ThinkingLevel.HIGH, AnthropicThinkingForm.BUDGET))
        assertEquals(AnthropicThinkingPlan.Budget(24576), plan(ThinkingLevel.VERY_HIGH, AnthropicThinkingForm.BUDGET))
        assertEquals(AnthropicThinkingPlan.Budget(32000), plan(ThinkingLevel.MAX, AnthropicThinkingForm.BUDGET))
    }

    @Test
    fun noneAlwaysOmitted() {
        for (level in ThinkingLevel.entries) {
            assertEquals(AnthropicThinkingPlan.Omitted, plan(level, AnthropicThinkingForm.NONE), "NONE 形态 $level 应剥离 thinking")
        }
    }

    // ── thinkingOn 标志：决定是否剥离 temperature/top_p/top_k ──────────────────

    @Test
    fun thinkingOnFlags() {
        assertFalse(plan(ThinkingLevel.OFF, AnthropicThinkingForm.ADAPTIVE).thinkingOn)
        assertFalse(plan(ThinkingLevel.OFF, AnthropicThinkingForm.BUDGET).thinkingOn)
        assertFalse(plan(ThinkingLevel.MEDIUM, AnthropicThinkingForm.NONE).thinkingOn)
        assertTrue(plan(ThinkingLevel.MEDIUM, AnthropicThinkingForm.ADAPTIVE).thinkingOn)
        assertTrue(plan(ThinkingLevel.MEDIUM, AnthropicThinkingForm.BUDGET).thinkingOn)
        assertTrue(plan(ThinkingLevel.MAX, AnthropicThinkingForm.ADAPTIVE).thinkingOn)
    }

    // ── max_tokens 联动：budget 形态抬高预留正文，其余原样 ─────────────────────

    @Test
    fun effectiveMaxTokensBudgetRaises() {
        // requested 太小 → 抬到 budget + 1024
        assertEquals(9216, AnthropicThinkingMapper.effectiveMaxTokens(64, AnthropicThinkingPlan.Budget(8192)))
        assertEquals(5120, AnthropicThinkingMapper.effectiveMaxTokens(100, AnthropicThinkingPlan.Budget(4096)))
        assertEquals(33024, AnthropicThinkingMapper.effectiveMaxTokens(1, AnthropicThinkingPlan.Budget(32000)))
        // requested 已足够大 → 保留 requested
        assertEquals(20000, AnthropicThinkingMapper.effectiveMaxTokens(20000, AnthropicThinkingPlan.Budget(8192)))
    }

    @Test
    fun effectiveMaxTokensNonBudgetPassthrough() {
        assertEquals(64, AnthropicThinkingMapper.effectiveMaxTokens(64, AnthropicThinkingPlan.Adaptive("medium")))
        assertEquals(64, AnthropicThinkingMapper.effectiveMaxTokens(64, AnthropicThinkingPlan.Omitted))
        assertEquals(64, AnthropicThinkingMapper.effectiveMaxTokens(64, AnthropicThinkingPlan.Disabled))
    }

    @Test
    fun budgetHardConstraintBudgetBelowMaxTokens() {
        // 04 分册 §5.1 硬约束：budget_tokens 必须 < max_tokens（即便 requested=1 也成立）
        for (level in ThinkingLevel.entries) {
            val p = plan(level, AnthropicThinkingForm.BUDGET)
            if (p is AnthropicThinkingPlan.Budget) {
                val max = AnthropicThinkingMapper.effectiveMaxTokens(1, p)
                assertTrue(p.budgetTokens < max, "$level: budget ${p.budgetTokens} 应 < max_tokens $max")
                assertTrue(p.budgetTokens >= 1024, "$level: budget 应 ≥1024")
            }
        }
    }
}