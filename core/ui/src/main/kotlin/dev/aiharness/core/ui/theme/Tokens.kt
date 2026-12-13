package dev.aiharness.core.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 非颜色设计令牌：浅色/深色**共享同一份**（PocketPal 模式，01 分册）。
 *
 * 只有颜色随主题变化；间距/圆角/字号不随主题变化，
 * 这样切主题时版面几何完全不动，便于浅/深双主题截图对比（计划书 §9.1）。
 */
object Tokens {
    // 间距阶梯（4dp 基数）
    val spaceXs: Dp = 4.dp
    val spaceSm: Dp = 8.dp
    val spaceMd: Dp = 12.dp
    val spaceLg: Dp = 16.dp
    val spaceXl: Dp = 24.dp
    val spaceXxl: Dp = 32.dp

    // 圆角见下方 Radius，字号见 AppType；旧版 corner*/text* 令牌已无调用方，S12 删除。
    val cornerPill: Dp = 999.dp

    // 组件尺寸
    val minTouchTarget: Dp = 48.dp   // 无障碍最小可点击区域
    val iconSm: Dp = 18.dp
    val iconMd: Dp = 24.dp
    val settingRowHeight: Dp = 56.dp
    val cardElevation: Dp = 0.dp
}

/** 2.0 圆角；胶囊内用大半径，由形状按尺寸收敛。 */
object Radius {
    val sm = 10.dp
    val md = 14.dp
    val lg = 20.dp
    val sheet = 28.dp
    val pill = 999.dp
}

/** 2.0 的 M3 形状映射；胶囊由组件单独使用。 */
fun appShapes(): Shapes = Shapes(
    extraSmall = RoundedCornerShape(Radius.sm),
    small = RoundedCornerShape(Radius.sm),
    medium = RoundedCornerShape(Radius.md),
    large = RoundedCornerShape(Radius.lg),
    extraLarge = RoundedCornerShape(Radius.sheet),
)