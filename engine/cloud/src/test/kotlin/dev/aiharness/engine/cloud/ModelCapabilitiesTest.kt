package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.CapabilitySource
import dev.aiharness.core.engine.ModelCapabilities
import dev.aiharness.core.engine.ModelCapabilitiesPatch
import dev.aiharness.core.engine.ThinkingForm
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.ThinkingSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 能力档案领域类型（core/engine-api）：ThinkingSpec 支持判定、手工修正合并、有效上下文上限。
 * 纯函数离线测。放在 engine/cloud 测试源集（verify-jvm.sh 收集），被测类型在 core/engine-api。
 */
class ModelCapabilitiesTest {

    private val allLevels = ThinkingLevel.entries

    // ── ThinkingSpec 支持判定 ───────────────────────────────────────────────

    @Test
    fun noneNotSupported() {
        val spec = ThinkingSpec(ThinkingForm.NONE)
        assertFalse(spec.supported)
        assertFalse(spec.supports(ThinkingLevel.MEDIUM))
    }

    @Test
    fun effortSupportsListedLevels() {
        val spec = ThinkingSpec(ThinkingForm.EFFORT, allLevels)
        assertTrue(spec.supported)
        assertTrue(spec.supports(ThinkingLevel.OFF))
        assertTrue(spec.supports(ThinkingLevel.MAX))
    }

    @Test
    fun effortPartialLevels() {
        val spec = ThinkingSpec(ThinkingForm.EFFORT, listOf(ThinkingLevel.HIGH, ThinkingLevel.MAX))
        assertTrue(spec.supported)
        assertTrue(spec.supports(ThinkingLevel.HIGH))
        assertFalse(spec.supports(ThinkingLevel.LOW))
    }

    @Test
    fun fixedAlwaysSupportedEvenWithoutLevels() {
        val spec = ThinkingSpec(ThinkingForm.FIXED)
        assertTrue(spec.supported)
        assertTrue(spec.supports(ThinkingLevel.MEDIUM))
    }

    @Test
    fun switchOnOff() {
        val spec = ThinkingSpec(ThinkingForm.SWITCH, listOf(ThinkingLevel.OFF, ThinkingLevel.MEDIUM))
        assertTrue(spec.supported)
        assertTrue(spec.supports(ThinkingLevel.OFF))
        assertFalse(spec.supports(ThinkingLevel.HIGH))
    }

    @Test
    fun emptyLevelsNotSupportedForNonFixed() {
        assertFalse(ThinkingSpec(ThinkingForm.BUDGET, emptyList()).supported)
        assertFalse(ThinkingSpec(ThinkingForm.ADAPTIVE_EFFORT, emptyList()).supported)
    }

    // ── 手工修正合并 ────────────────────────────────────────────────────────

    @Test
    fun overrideAppliesNonNullAndMarksManual() {
        val base = ModelCapabilities(
            contextWindow = 200_000, vision = true, tools = true,
            thinking = ThinkingSpec(ThinkingForm.ADAPTIVE_EFFORT, allLevels),
            source = CapabilitySource.BUILTIN_RULE,
        )
        val patched = base.applyOverride(ModelCapabilitiesPatch(contextWindow = 50_000, vision = false))
        assertEquals(50_000, patched.contextWindow)
        assertFalse(patched.vision)
        assertTrue(patched.tools, "未覆盖字段保持原值")
        assertEquals(CapabilitySource.USER_MANUAL, patched.source)
        assertEquals(base.thinking, patched.thinking, "thinking 未覆盖保持原值")
    }

    @Test
    fun emptyOverrideStillMarksManual() {
        val base = ModelCapabilities(contextWindow = 128_000, source = CapabilitySource.PROBED)
        val patched = base.applyOverride(ModelCapabilitiesPatch())
        assertEquals(128_000, patched.contextWindow)
        assertEquals(CapabilitySource.USER_MANUAL, patched.source)
    }

    @Test
    fun overrideThinkingReplacesWholesale() {
        val base = ModelCapabilities(thinking = ThinkingSpec(ThinkingForm.EFFORT, allLevels))
        val newSpec = ThinkingSpec(ThinkingForm.NONE)
        val patched = base.applyOverride(ModelCapabilitiesPatch(thinking = newSpec))
        assertEquals(newSpec, patched.thinking)
        assertFalse(patched.thinking.supported)
    }

    // ── 有效上下文上限 min(模型窗口, 用户上限) ──────────────────────────────

    @Test
    fun effectiveLimitTakesMin() {
        val caps = ModelCapabilities(contextWindow = 200_000)
        assertEquals(4_096, caps.effectiveContextLimit(4_096))
        assertEquals(200_000, caps.effectiveContextLimit(500_000))
        assertEquals(200_000, caps.effectiveContextLimit(200_000))
    }

    @Test
    fun effectiveLimitUnknownWindowUsesUserLimit() {
        val caps = ModelCapabilities(contextWindow = null)
        assertEquals(4_096, caps.effectiveContextLimit(4_096))
        assertNull(caps.effectiveContextLimit(null))
    }

    @Test
    fun effectiveLimitNoUserLimitUsesWindow() {
        assertEquals(200_000, ModelCapabilities(contextWindow = 200_000).effectiveContextLimit(null))
    }
}