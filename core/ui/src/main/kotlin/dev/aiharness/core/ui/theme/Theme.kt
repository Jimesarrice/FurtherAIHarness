package dev.aiharness.core.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext

/** 把非颜色令牌也放进 CompositionLocal，组件不必到处 import Tokens。 */
val LocalTokens = staticCompositionLocalOf { Tokens }

/** 应用主题的扩展令牌入口。 */
object AppTheme {
    val extendedColors: ExtendedColors
        @Composable get() = LocalExtendedColors.current
}

/**
 * 应用主题入口（R15）。
 *
 * @param mode 用户选择的三态；SYSTEM 时读系统深色设置。
 * @param dynamicColor Android 12+ 动态取色（Material You）。默认关：
 *        动态取色会覆盖品牌色，且不同壁纸下截图不可复现，
 *        与计划书 §9.1「浅/深双主题截图对比」冲突，故只在用户显式打开时启用。
 *
 * 深色判定统一走 [resolveDark]，不在这里另写一套 when，避免逻辑漂移。
 */
@Composable
fun AiHarnessTheme(
    mode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = false,
    liquidGlassEnabled: Boolean = false,
    content: @Composable () -> Unit,
) {
    val dark = resolveDark(mode, isSystemInDarkTheme())
    val context = LocalContext.current
    val colors = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> DarkColors
        else -> LightColors
    }

    CompositionLocalProvider(
        LocalTokens provides Tokens,
        LocalExtendedColors provides if (dark) DarkExtendedColors else LightExtendedColors,
        LocalGlowPalette provides DefaultGlowPalette,
        LocalReducedMotion provides rememberReducedMotion(),
        LocalLiquidGlassEnabled provides liquidGlassEnabled,
        LocalLiquidGlassDarkTheme provides dark,
    ) {
        MaterialTheme(
            colorScheme = colors,
            typography = MaterialTheme.typography,
            shapes = Shapes(
                extraSmall = RoundedCornerShape(8.dp),
                small = RoundedCornerShape(12.dp),
                medium = RoundedCornerShape(16.dp),
                large = RoundedCornerShape(20.dp),
                extraLarge = RoundedCornerShape(24.dp),
            ),
            content = content,
        )
    }
}