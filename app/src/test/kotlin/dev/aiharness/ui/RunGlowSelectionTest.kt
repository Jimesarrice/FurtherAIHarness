package dev.aiharness.ui

import dev.aiharness.core.ui.effects.GlowEngine
import dev.aiharness.core.ui.effects.GlowPhase
import dev.aiharness.core.ui.effects.GlowState
import dev.aiharness.feature.chat.ChatActivity
import dev.aiharness.navigation.Destination
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RunGlowSelectionTest {
    private val runningChat = ChatActivity(
        title = "Cloud chat",
        running = true,
        awaitingApproval = false,
        engine = GlowEngine.CLOUD,
        phase = GlowPhase.STREAMING,
    )

    @Test
    fun `only the current chat provides a glow`() {
        val activities = mapOf("running" to runningChat)
        assertEquals(runningChat, visibleChatActivity(Destination.CHAT, "running", activities))
        assertNull(selectRunGlow(true, visibleChatActivity(Destination.CHAT, "other", activities), false))
        assertNull(visibleChatActivity(Destination.CHAT, null, activities))
        assertNull(visibleChatActivity(Destination.SETTINGS, "running", activities))
    }

    @Test
    fun `local TTS fills in when no chat glow is visible`() {
        val thin = GlowState(GlowEngine.LOCAL, GlowPhase.PREPARING, thin = true)
        assertEquals(thin, selectRunGlow(true, null, true))
        assertEquals(thin, selectRunGlow(true, runningChat.copy(running = false), true))
        assertNull(selectRunGlow(true, null, false))
    }

    @Test
    fun `visible chat takes precedence over local TTS`() {
        assertEquals(GlowState(GlowEngine.CLOUD, GlowPhase.STREAMING), selectRunGlow(true, runningChat, true))
    }

    @Test
    fun `disabling run glow hides both sources`() {
        assertNull(selectRunGlow(false, runningChat, false))
        assertNull(selectRunGlow(false, null, true))
        assertNull(selectRunGlow(false, runningChat, true))
    }
}
