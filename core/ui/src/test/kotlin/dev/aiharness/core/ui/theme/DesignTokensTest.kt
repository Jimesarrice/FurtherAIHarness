package dev.aiharness.core.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 固定 2.0 视觉令牌，避免在页面迁移前意外漂移。 */
class DesignTokensTest {
    @Test
    fun glowStopsAndPeriodsMatchDesign() = with(DefaultGlowPalette) {
        assertEquals(listOf(Color(0xFF3DE0FF), Color(0xFF4D7CFF), Color(0xFFA35BFF)), local)
        assertEquals(listOf(Color(0xFFFFB547), Color(0xFFFF6B4A), Color(0xFFFF3D7F)), cloud)
        assertEquals(Color(0xFFFF453A), error)
        assertEquals(2_400, localBreathingPeriodMillis)
        assertEquals(12_000, localRotationPeriodMillis)
        assertEquals(4_000, cloudFlowPeriodMillis)
    }

    @Test
    fun localHuesAreCoolAndCloudHuesAreWarm() {
        for (color in DefaultGlowPalette.local) {
            val hue = hueDegrees(color)
            assertTrue("端侧光效色相 $hue 不在青蓝紫范围内", hue in 175f..285f)
        }
        for (color in DefaultGlowPalette.cloud) {
            val hue = hueDegrees(color)
            assertTrue("在线光效色相 $hue 不在玫红至琥珀范围内", hue >= 330f || hue <= 50f)
        }
    }

    @Test
    fun reducedMotionTruthTable() {
        val cases = listOf(
            0f to true,
            -0f to true,
            1f to false,
            0.5f to false,
            Float.NaN to true,
            -1f to true,
            Float.NEGATIVE_INFINITY to true,
            Float.POSITIVE_INFINITY to true,
        )
        for ((scale, expected) in cases) {
            assertEquals("动画倍率 $scale", expected, isReducedMotion(scale))
        }
    }

    @Test
    fun typeScaleUsesSystemFontAndPinnedSizes() {
        val styles = listOf(
            AppType.LargeTitle to 34.sp,
            AppType.Title1 to 28.sp,
            AppType.Title2 to 22.sp,
            AppType.Title3 to 20.sp,
            AppType.Headline to 17.sp,
            AppType.Body to 17.sp,
            AppType.Callout to 16.sp,
            AppType.Subhead to 15.sp,
            AppType.Footnote to 13.sp,
            AppType.Caption to 12.sp,
        )
        for ((style, size) in styles) {
            assertEquals(size, style.fontSize)
            assertEquals(FontFamily.Default, style.fontFamily)
            assertTrue(style.lineHeight > style.fontSize)
        }
        assertEquals(FontWeight.SemiBold, AppType.Headline.fontWeight)
    }

    @Test
    fun radiiMatchDesign() {
        assertEquals(10.dp, Radius.sm)
        assertEquals(14.dp, Radius.md)
        assertEquals(20.dp, Radius.lg)
        assertEquals(28.dp, Radius.sheet)
        assertEquals(999.dp, Radius.pill)
    }

    @Test
    fun motionParametersMatchDesign() {
        val default = Motion.springDefault<Float>()
        val bouncy = Motion.springBouncy<Float>()
        assertEquals(0.92f, default.dampingRatio, 0f)
        assertEquals(0.76f, bouncy.dampingRatio, 0f)
        assertEquals(450f, default.stiffness, 0f)
        assertEquals(460f, bouncy.stiffness, 0f)
        assertEquals(200, Motion.durationShort)
        assertEquals(350, Motion.durationMedium)
        assertEquals(500, Motion.durationLong)
    }

    private fun hueDegrees(color: Color): Float {
        val (r, g, b) = color
        val max = maxOf(r, g, b)
        val chroma = max - minOf(r, g, b)
        if (chroma == 0f) return Float.NaN
        val sector = when (max) {
            r -> (g - b) / chroma
            g -> (b - r) / chroma + 2f
            else -> (r - g) / chroma + 4f
        }
        return (sector * 60f + 360f) % 360f
    }
}
