package dev.aiharness.core.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

private val Ink = Color(0xFF17181B)
private val Paper = Color(0xFFFFFFFF)
// Keep the light accent dark enough for white button text; the dark accent uses the launcher's cyan stop.
private val Brand = Color(0xFF006C9F)
private val Teal = Color(0xFF08766C)
private val BrightBrand = Color(0xFF38C8EF)
private val LightTeal = Color(0xFF83D9CB)

val LightColors: ColorScheme = lightColorScheme(
    primary = Brand,
    onPrimary = Paper,
    primaryContainer = Color(0xFFD5F2FF),
    onPrimaryContainer = Color(0xFF003D56),
    secondary = Color(0xFF5F6368),
    onSecondary = Paper,
    secondaryContainer = Color(0xFFEDF0F3),
    onSecondaryContainer = Ink,
    tertiary = Teal,
    onTertiary = Paper,
    tertiaryContainer = Color(0xFFE0F2EF),
    onTertiaryContainer = Color(0xFF084C46),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Paper,
    onBackground = Ink,
    surface = Paper,
    onSurface = Ink,
    surfaceVariant = Color(0xFFF2F3F5),
    onSurfaceVariant = Color(0xFF5F6368),
    outline = Color(0xFF8A8F98),
    outlineVariant = Color(0xFFE5E7EB),
    inverseSurface = Color(0xFF2F3033),
    inverseOnSurface = Color(0xFFF1F0F4),
    inversePrimary = BrightBrand,
    surfaceTint = Brand,
    surfaceDim = Color(0xFFDEDFE2),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAFAFB),
    surfaceContainer = Color(0xFFF5F6F7),
    surfaceContainerHigh = Color(0xFFEFF0F2),
    surfaceContainerHighest = Color(0xFFE9EAED),
)

val DarkColors: ColorScheme = darkColorScheme(
    primary = BrightBrand,
    onPrimary = Color(0xFF003447),
    primaryContainer = Color(0xFF073D52),
    onPrimaryContainer = Color(0xFFC3F0FF),
    secondary = Color(0xFFB5B9C0),
    onSecondary = Color(0xFF1D2025),
    secondaryContainer = Color(0xFF2C323A),
    onSecondaryContainer = Color(0xFFE2E6EC),
    tertiary = LightTeal,
    onTertiary = Color(0xFF0B3732),
    tertiaryContainer = Color(0xFF174842),
    onTertiaryContainer = Color(0xFFBEF2E8),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF101114),
    onBackground = Color(0xFFE8E9EC),
    surface = Color(0xFF101114),
    onSurface = Color(0xFFE8E9EC),
    surfaceVariant = Color(0xFF1D2025),
    onSurfaceVariant = Color(0xFFB5B9C0),
    outline = Color(0xFF8C9099),
    outlineVariant = Color(0xFF2E3238),
    inverseSurface = Color(0xFFE8E9EC),
    inverseOnSurface = Color(0xFF2F3033),
    inversePrimary = Brand,
    surfaceTint = BrightBrand,
    surfaceDim = Color(0xFF0B0C0E),
    surfaceBright = Color(0xFF2A2D33),
    surfaceContainerLowest = Color(0xFF0B0C0E),
    surfaceContainerLow = Color(0xFF121317),
    surfaceContainer = Color(0xFF181A1E),
    surfaceContainerHigh = Color(0xFF1E2025),
    surfaceContainerHighest = Color(0xFF24272D),
)

/** 分组列表的底色、文字层级和状态色，不随动态取色变化。 */
@Immutable
data class ExtendedColors(
    val groupedBackground: Color,
    val groupedCell: Color,
    val separator: Color,
    val label: Color,
    val secondaryLabel: Color,
    val tertiaryLabel: Color,
    val success: Color,
    val warning: Color,
    val modelReadyContainer: Color,
    val modelPendingContainer: Color,
    val destructive: Color,
)

val LightExtendedColors = ExtendedColors(
    groupedBackground = Color(0xFFF2F3F5),
    groupedCell = Paper,
    separator = Color(0xFFE5E7EB),
    label = Ink,
    secondaryLabel = Color(0xFF5F6368),
    tertiaryLabel = Color(0xFF777C85),
    success = Color(0xFF18794E),
    warning = Color(0xFF9A6700),
    modelReadyContainer = Color(0xFFE3F7EF),
    modelPendingContainer = Color(0xFFFFF0D5),
    destructive = Color(0xFFBA1A1A),
)

val DarkExtendedColors = ExtendedColors(
    groupedBackground = Color(0xFF101114),
    groupedCell = Color(0xFF1D2025),
    separator = Color(0xFF2E3238),
    label = Color(0xFFE8E9EC),
    secondaryLabel = Color(0xFFB5B9C0),
    tertiaryLabel = Color(0xFF8C9099),
    success = Color(0xFF58D69A),
    warning = Color(0xFFFFB547),
    modelReadyContainer = Color(0xFF17342D),
    modelPendingContainer = Color(0xFF392C1A),
    destructive = Color(0xFFFFB4AB),
)

/** 独立于 M3 色板的扩展色。 */
val LocalExtendedColors = staticCompositionLocalOf { LightExtendedColors }