package dev.aiharness.core.ui.theme

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import java.util.Collections

/** 端侧冷光、在线暖光；周期单位为毫秒，不包含绘制逻辑。 */
data class GlowPalette(
    val local: List<Color>,
    val cloud: List<Color>,
    val error: Color,
    val localBreathingPeriodMillis: Int,
    val localRotationPeriodMillis: Int,
    val cloudFlowPeriodMillis: Int,
)

internal val DefaultGlowPalette = GlowPalette(
    local = Collections.unmodifiableList(listOf(Color(0xFF3DE0FF), Color(0xFF4D7CFF), Color(0xFFA35BFF))),
    cloud = Collections.unmodifiableList(listOf(Color(0xFFFFB547), Color(0xFFFF6B4A), Color(0xFFFF3D7F))),
    error = Color(0xFFFF453A),
    localBreathingPeriodMillis = 2_400,
    localRotationPeriodMillis = 12_000,
    cloudFlowPeriodMillis = 4_000,
)

/** 深浅主题共用同一套光效色板。 */
val LocalGlowPalette = staticCompositionLocalOf { DefaultGlowPalette }
