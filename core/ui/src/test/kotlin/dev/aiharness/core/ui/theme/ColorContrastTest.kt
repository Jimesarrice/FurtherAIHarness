package dev.aiharness.core.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * 颜色对比度门禁：Color.kt 声称「正文/背景按 WCAG AA（≥4.5:1）取值」，
 * 这里把该声称变成可复跑的断言，而不是注释里的一句话。
 *
 * 相对亮度公式与对比度公式取自 WCAG 2.1 定义（sRGB 线性化 + 0.05 偏移）。
 * 纯数学，不依赖 Android 运行时。
 */
class ColorContrastTest {

    private fun channel(c: Float): Double {
        val v = c.toDouble()
        return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(c: Color): Double =
        0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        val hi = maxOf(la, lb)
        val lo = minOf(la, lb)
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun assertAa(name: String, fg: Color, bg: Color, minimum: Double = 4.5) {
        val r = contrast(fg, bg)
        assertTrue("$name 对比度 ${"%.2f".format(r)}:1 低于 WCAG AA $minimum:1", r >= minimum)
    }

    private fun assertExtendedColorsContrast(theme: String, colors: ExtendedColors) = with(colors) {
        for ((backgroundName, background) in listOf("groupedBackground" to groupedBackground, "groupedCell" to groupedCell)) {
            assertAa("$theme label/$backgroundName", label, background)
            assertAa("$theme secondaryLabel/$backgroundName", secondaryLabel, background)
            assertAa("$theme tertiaryLabel/$backgroundName", tertiaryLabel, background, minimum = 3.0)
        }
        assertAa("$theme destructive/groupedCell", destructive, groupedCell, minimum = 3.0)
        assertAa("$theme success/groupedCell", success, groupedCell, minimum = 3.0)
        assertAa("$theme warning/groupedCell", warning, groupedCell, minimum = 3.0)
    }

    @Test
    fun lightExtendedColorsMeetContrastThresholds() {
        assertExtendedColorsContrast("light", LightExtendedColors)
    }

    @Test
    fun darkExtendedColorsMeetContrastThresholds() {
        assertExtendedColorsContrast("dark", DarkExtendedColors)
    }

    @Test
    fun lightSchemeBodyTextMeetsAa() {
        val s = LightColors
        assertAa("light onBackground/background", s.onBackground, s.background)
        assertAa("light onSurface/surface", s.onSurface, s.surface)
        assertAa("light onSurfaceVariant/surfaceVariant", s.onSurfaceVariant, s.surfaceVariant)
        assertAa("light onPrimary/primary", s.onPrimary, s.primary)
        assertAa("light onPrimaryContainer/primaryContainer", s.onPrimaryContainer, s.primaryContainer)
        assertAa("light onError/error", s.onError, s.error)
    }

    @Test
    fun darkSchemeBodyTextMeetsAa() {
        val s = DarkColors
        assertAa("dark onBackground/background", s.onBackground, s.background)
        assertAa("dark onSurface/surface", s.onSurface, s.surface)
        assertAa("dark onSurfaceVariant/surfaceVariant", s.onSurfaceVariant, s.surfaceVariant)
        assertAa("dark onPrimary/primary", s.onPrimary, s.primary)
        assertAa("dark onPrimaryContainer/primaryContainer", s.onPrimaryContainer, s.primaryContainer)
        assertAa("dark onError/error", s.onError, s.error)
    }

    @Test
    fun primaryAccentsMeetAaOnSettingsAndControlSurfaces() {
        assertAa("White text on light primary", Color.White, LightColors.primary)
        for ((scheme, extended) in listOf(LightColors to LightExtendedColors, DarkColors to DarkExtendedColors)) {
            assertAa("Settings action label", scheme.primary, extended.groupedCell)
            assertAa("Selected control label", scheme.primary, scheme.primaryContainer)
            assertAa("Inverse action label", scheme.inversePrimary, scheme.inverseSurface)
        }
    }

    @Test
    fun modelCardTextMeetsAaInBothThemes() {
        for ((scheme, extended) in listOf(LightColors to LightExtendedColors, DarkColors to DarkExtendedColors)) {
            for (container in listOf(extended.modelReadyContainer, extended.modelPendingContainer)) {
                assertAa("Card body", scheme.onSurface, container)
                assertAa("Card highlight and cancel action", scheme.primary, container)
                assertAa("Card error message", scheme.error, container)
            }
        }
    }

    @Test
    fun largeTextAndUiComponentsMeetAaLarge() {
        // 大字/图标类只要求 3:1（WCAG AA 对 large text 与非文本对比度的口径）。
        assertTrue(contrast(LightColors.outline, LightColors.background) >= 3.0)
        assertTrue(contrast(DarkColors.outline, DarkColors.background) >= 3.0)
    }

    @Test
    fun darkBackgroundIsNotPureBlack() {
        // 深色态刻意不用纯黑：长时间阅读更舒适，也让卡片层次可见。
        assertTrue(DarkColors.background != Color.Black)
        assertTrue(luminance(DarkColors.background) > 0.0)
    }
}