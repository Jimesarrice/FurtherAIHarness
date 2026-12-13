package dev.aiharness.core.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.ui.theme.Motion

/** Visual indicator only. The containing row owns touch and switch semantics. */
@Composable
internal fun GlassSwitchIndicator(checked: Boolean, enabled: Boolean) {
    val progress by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = if (LocalReducedMotion.current) snap() else Motion.springDefault(),
        label = "glass switch",
    )
    val colors = AppTheme.extendedColors
    val offTrack = MaterialTheme.colorScheme.surfaceContainerHigh
    val onTrack = colors.success
    val onThumb = if (onTrack.luminance() < 0.3f) Color.White else Color(0xFF17181B)
    Canvas(Modifier.size(48.dp, 28.dp)) {
        val fraction = progress.coerceIn(0f, 1f)
        val alpha = if (enabled) 1f else 0.5f
        val stroke = 1.dp.toPx()
        val radius = size.height / 2f
        val minX = radius
        val maxX = size.width - radius
        val travel = if (layoutDirection == LayoutDirection.Rtl) 1f - fraction else fraction
        val thumb = Offset(minX + (maxX - minX) * travel, radius)
        drawRoundRect(lerp(offTrack, onTrack, fraction).copy(alpha = alpha), cornerRadius = CornerRadius(radius))
        drawRoundRect(
            lerp(colors.secondaryLabel, onTrack, fraction).copy(alpha = alpha),
            topLeft = Offset(stroke / 2, stroke / 2),
            size = Size(size.width - stroke, size.height - stroke),
            cornerRadius = CornerRadius(radius - stroke / 2),
            style = Stroke(stroke),
        )
        drawCircle(lerp(colors.secondaryLabel, onThumb, fraction).copy(alpha = alpha), radius - 4.dp.toPx(), thumb)
    }
}
