package dev.aiharness.feature.chat

import androidx.compose.ui.graphics.Color
import dev.aiharness.core.ui.theme.GlowPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 芯片色点按角色区分：端侧（本机）取冷色，在线取暖色，二者不同。 */
class ChatModelDotTest {

    private val palette = GlowPalette(
        local = listOf(Color(0xFF3DE0FF), Color(0xFF4D7CFF)),
        cloud = listOf(Color(0xFFFFB547), Color(0xFFFF6B4A)),
        error = Color(0xFFFF453A),
        localBreathingPeriodMillis = 1,
        localRotationPeriodMillis = 1,
        cloudFlowPeriodMillis = 1,
    )

    @Test
    fun localUsesColdDot() {
        assertEquals(palette.local.first(), chatModelDotColor(isLocal = true, palette = palette))
    }

    @Test
    fun onlineUsesWarmDot() {
        assertEquals(palette.cloud.first(), chatModelDotColor(isLocal = false, palette = palette))
    }

    @Test
    fun localAndOnlineDotsDiffer() {
        assertNotEquals(
            chatModelDotColor(isLocal = true, palette = palette),
            chatModelDotColor(isLocal = false, palette = palette),
        )
    }
}
