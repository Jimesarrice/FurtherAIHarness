package dev.aiharness.core.context

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 上下文预算分配（07 分册 §1.2）：总预算 min(窗口,用户上限) − 预留输出 − 固定开销 − 5% 余量 = 历史预算。
 */
class ContextBudgetTest {

    @Test
    fun effectiveLimitTakesMin() {
        assertEquals(4096, ContextBudgetCalculator.effectiveLimit(200_000, 4096))
        assertEquals(200_000, ContextBudgetCalculator.effectiveLimit(200_000, 500_000))
        assertEquals(200_000, ContextBudgetCalculator.effectiveLimit(200_000, null))
        assertEquals(4096, ContextBudgetCalculator.effectiveLimit(null, 4096))
        assertNull(ContextBudgetCalculator.effectiveLimit(null, null))
    }

    @Test
    fun fullBudgetAllocation() {
        val b = ContextBudgetCalculator.compute(
            BudgetInput(
                contextWindow = 200_000, userLimit = 4096, reservedOutput = 1024,
                systemTokens = 100, toolsTokens = 50, attachmentTokens = 0,
            )
        )
        assertEquals(4096, b.totalBudget)               // min(200000,4096)
        assertEquals(150, b.fixedOverhead)              // 100+50+0
        assertEquals(204, b.safetyMargin)               // floor(4096×0.05)=204
        assertEquals(2718, b.historyBudget)             // 4096−1024−150−204
        assertFalse(b.exhausted)
    }

    @Test
    fun userLimitClampedToWindow() {
        val b = ContextBudgetCalculator.compute(
            BudgetInput(contextWindow = 4096, userLimit = 100_000, reservedOutput = 512)
        )
        assertEquals(4096, b.totalBudget)
    }

    @Test
    fun attachmentCountsIntoFixedOverhead() {
        val b = ContextBudgetCalculator.compute(
            BudgetInput(contextWindow = 100_000, reservedOutput = 1000, systemTokens = 200, toolsTokens = 300, attachmentTokens = 1333)
        )
        assertEquals(1833, b.fixedOverhead)             // 200+300+1333
        // 100000 − 1000 − 1833 − 5000 = 92167
        assertEquals(92167, b.historyBudget)
    }

    @Test
    fun exhaustedWhenReservedExceedsTotal() {
        val b = ContextBudgetCalculator.compute(
            BudgetInput(contextWindow = 1000, reservedOutput = 2000)
        )
        assertEquals(0, b.historyBudget)
        assertTrue(b.exhausted)
    }

    @Test
    fun historyNeverNegative() {
        val b = ContextBudgetCalculator.compute(
            BudgetInput(contextWindow = 1000, reservedOutput = 900, systemTokens = 500)
        )
        assertTrue(b.historyBudget >= 0)
        assertEquals(0, b.historyBudget)
    }

    @Test
    fun unknownWindowUsesUserLimit() {
        val b = ContextBudgetCalculator.compute(
            BudgetInput(contextWindow = null, userLimit = 8192, reservedOutput = 1024)
        )
        assertEquals(8192, b.totalBudget)
        // 8192 − 1024 − 0 − floor(8192×0.05)=409 → 6759
        assertEquals(6759, b.historyBudget)
    }

    @Test
    fun bothUnknownZeroBudget() {
        val b = ContextBudgetCalculator.compute(BudgetInput(reservedOutput = 1024))
        assertEquals(0, b.totalBudget)
        assertEquals(0, b.historyBudget)
        assertTrue(b.exhausted)
    }

    @Test
    fun customSafetyMargin() {
        val b = ContextBudgetCalculator.compute(
            BudgetInput(contextWindow = 10_000, reservedOutput = 0, safetyMarginRatio = 0.10)
        )
        assertEquals(1000, b.safetyMargin)
        assertEquals(9000, b.historyBudget)
    }
}