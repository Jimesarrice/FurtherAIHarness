package dev.aiharness.feature.chat

import dev.aiharness.core.ui.effects.GlowEngine
import dev.aiharness.core.ui.effects.GlowPhase
import dev.aiharness.core.ui.effects.GlowState
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChatActivityGlowTest {
    private val local = ChatActivity("Chat", true, false, GlowEngine.LOCAL, GlowPhase.PREPARING)

    @Test
    fun `idle or incomplete state has no glow`() {
        assertNull(local.copy(running = false).glowState())
        assertNull(local.copy(engine = null).glowState())
        assertNull(local.copy(phase = null).glowState())
    }

    @Test
    fun `local preparing has a full local glow`() {
        assertEquals(GlowState(GlowEngine.LOCAL, GlowPhase.PREPARING), local.glowState())
    }

    @Test
    fun `cloud streaming maps to cloud glow`() {
        val cloud = local.copy(engine = GlowEngine.CLOUD, phase = GlowPhase.STREAMING)
        assertEquals(GlowState(GlowEngine.CLOUD, GlowPhase.STREAMING), cloud.glowState())
    }

    @Test
    fun `outstanding tool shows tool glow`() {
        assertEquals(GlowState(GlowEngine.LOCAL, GlowPhase.TOOL), local.copy(phase = GlowPhase.TOOL).glowState())
    }

    @Test
    fun `approval overrides both tool and streaming glow`() {
        for (phase in listOf(GlowPhase.TOOL, GlowPhase.STREAMING)) {
            assertEquals(
                GlowState(GlowEngine.LOCAL, GlowPhase.AWAITING_APPROVAL),
                local.copy(phase = phase, awaitingApproval = true).glowState(),
            )
        }
    }
}
