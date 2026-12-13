package dev.aiharness.core.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** 2.0 字阶：使用系统字体，字号和行高随系统缩放。 */
object AppType {
    val LargeTitle = systemStyle(34, 41)
    val Title1 = systemStyle(28, 34)
    val Title2 = systemStyle(22, 28)
    val Title3 = systemStyle(20, 25)
    val Headline = systemStyle(17, 22, FontWeight.SemiBold)
    val Body = systemStyle(17, 22)
    val Callout = systemStyle(16, 21)
    val Subhead = systemStyle(15, 20)
    val Footnote = systemStyle(13, 18)
    val Caption = systemStyle(12, 16)

    private fun systemStyle(size: Int, height: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
        fontFamily = FontFamily.Default,
        fontSize = size.sp,
        lineHeight = height.sp,
        fontWeight = weight,
    )
}

/** 将 2.0 字阶映射到 M3，供页面迁移时启用。 */
fun appTypography(): Typography = Typography(
    displayLarge = AppType.LargeTitle,
    displayMedium = AppType.Title1,
    displaySmall = AppType.Title2,
    headlineLarge = AppType.Title1,
    headlineMedium = AppType.Title2,
    headlineSmall = AppType.Title3,
    titleLarge = AppType.Title3,
    titleMedium = AppType.Headline,
    titleSmall = AppType.Subhead,
    bodyLarge = AppType.Body,
    bodyMedium = AppType.Callout,
    bodySmall = AppType.Subhead,
    labelLarge = AppType.Callout,
    labelMedium = AppType.Footnote,
    labelSmall = AppType.Caption,
)
