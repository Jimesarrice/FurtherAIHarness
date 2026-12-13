package dev.aiharness.core.ui.effects

import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlowParamsTest {
    @Test
    fun preparingStreamingAndToolHaveTheSameFullGlow() {
        for (engine in GlowEngine.entries) {
            val local = engine == GlowEngine.LOCAL
            val rgb = if (local) listOf(0x3DE0FF, 0x4D7CFF, 0xA35BFF) else listOf(0xFFB547, 0xFF6B4A, 0xFF3D7F)
            for ((intensity, scale) in GlowIntensity.entries.zip(listOf(0.6f, 1f, 1.3f))) {
                val normal = glowParams(GlowState(engine, GlowPhase.STREAMING), intensity, false)
                assertEquals(normal, glowParams(GlowState(engine, GlowPhase.PREPARING), intensity, false))
                assertEquals(normal, glowParams(GlowState(engine, GlowPhase.TOOL), intensity, false))
                assertEquals(rgb, normal.colors.map { it.toArgb() and 0xFFFFFF })
                assertEquals(engine, normal.chipLabel)
                assertEquals(0.72f * scale, normal.alpha, 0.001f)
                assertEquals(if (local) 2400 else null, normal.breathPeriodMs)
                assertEquals(if (local) 12000 else 4000, normal.rotationPeriodMs)
                assertTrue(normal.flowing)
                assertEquals(1f, normal.flowSpeedMultiplier, 0f)
                assertEquals(34f, normal.bandWidthDp, 0f)
            }
        }
    }

    @Test
    fun approvalDimsAndStopsFlowWhilePreservingLocalBreathing() {
        for (engine in GlowEngine.entries) for (intensity in GlowIntensity.entries) {
            val state = GlowState(engine, GlowPhase.STREAMING)
            val normal = glowParams(state, intensity, false)
            val waiting = glowParams(state.copy(phase = GlowPhase.AWAITING_APPROVAL), intensity, false)
            assertEquals(
                normal.copy(alpha = normal.alpha * 0.4f, rotationPeriodMs = null, flowSpeedMultiplier = 0f, flowing = false),
                waiting,
            )
        }
    }

    @Test
    fun thinBandOnlyBreathesForEitherEngine() {
        for (engine in GlowEngine.entries) for (intensity in GlowIntensity.entries) {
            val state = GlowState(engine, GlowPhase.PREPARING)
            val normal = glowParams(state, intensity, false)
            val thin = glowParams(state.copy(thin = true), intensity, false)
            assertEquals(normal.alpha / 3f, thin.alpha, 0.001f)
            assertEquals(2400, thin.breathPeriodMs)
            assertNull(thin.rotationPeriodMs)
            assertFalse(thin.flowing)
            assertEquals(0f, thin.flowSpeedMultiplier, 0f)
            assertEquals(24f, thin.bandWidthDp, 0f)
        }
    }

    @Test
    fun reducedMotionKeepsOnlyAStaticOutlineForAllStates() {
        for (engine in GlowEngine.entries) for (phase in GlowPhase.entries) for (thin in listOf(false, true)) {
            val state = GlowState(engine, phase, thin = thin)
            val animated = glowParams(state, GlowIntensity.MEDIUM, false)
            val still = glowParams(state, GlowIntensity.MEDIUM, true)
            assertEquals(
                animated.copy(breathPeriodMs = null, rotationPeriodMs = null, flowSpeedMultiplier = 0f, flowing = false, bandWidthDp = 2f),
                still,
            )
        }
    }
}
