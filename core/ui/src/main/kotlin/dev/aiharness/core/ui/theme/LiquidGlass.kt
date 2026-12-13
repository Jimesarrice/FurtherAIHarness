package dev.aiharness.core.ui.theme

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.dp

val LocalLiquidGlassEnabled = staticCompositionLocalOf { false }
internal val LocalLiquidGlassDarkTheme = staticCompositionLocalOf { false }

/** Apply when [LocalLiquidGlassEnabled] is true. Use a transparent hosting Surface so the glass stays visible. */
@Composable
fun Modifier.liquidGlass(shape: Shape): Modifier {
    val dark = LocalLiquidGlassDarkTheme.current
    val softReflection = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    return drawWithCache {
        val contour = when (val outline = shape.createOutline(size, layoutDirection, this)) {
            is Outline.Generic -> outline.path
            is Outline.Rounded -> Path().apply { addRoundRect(outline.roundRect) }
            is Outline.Rectangle -> Path().apply { addRect(outline.rect) }
        }
        val body = Brush.verticalGradient(
            if (dark) listOf(Color(0xF3293643), Color(0xEC181C22), Color(0xF1223036))
            else listOf(Color(0xF9FFFFFF), Color(0xEDF0F5FA), Color(0xF7E9F3F5)),
        )
        val lip = Brush.linearGradient(
            0f to (if (dark) Color(0xFFADBDD4) else Color.White),
            0.28f to (if (dark) Color(0xFF738497) else Color(0xFFD2DFEE)),
            0.59f to (if (dark) Color(0xFF536275) else Color(0xFF98ADC7)),
            1f to (if (dark) Color(0xFF86B3AD) else Color(0xFF84A5AA)),
        )
        val sheen = if (softReflection && size.minDimension > 0f) Brush.radialGradient(
            listOf(Color.White.copy(alpha = if (dark) 0.16f else 0.82f), Color.Transparent),
            center = Offset(size.width * 0.24f, 0f),
            radius = size.width * 0.55f + size.height * 0.25f,
        ) else null
        val innerLip = if (dark) Color(0x368AC9E5) else Color(0x7273A6BE)
        val insetStroke = Stroke(width = 5.dp.toPx())
        val edgeStroke = Stroke(width = 2.dp.toPx())
        onDrawWithContent {
            clipPath(contour) {
                drawPath(contour, body)
                sheen?.let { drawPath(contour, it) }
                drawPath(contour, innerLip, style = insetStroke)
                drawPath(contour, lip, style = edgeStroke)
            }
            drawContent()
        }
    }
}
