package dev.aiharness.core.ui.components

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.tooling.preview.Preview
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.LocalGlowPalette
import dev.aiharness.core.ui.theme.Radius
import dev.aiharness.core.ui.theme.Tokens

/** 系统、端侧与在线三类执行路线。 */
enum class RouteKind { SYSTEM, LOCAL, CLOUD }

/** 路线标签；端侧用冷色，在线用暖色。 */
@Composable
fun RouteChip(route: RouteKind, label: String, modifier: Modifier = Modifier) {
    val colors = AppTheme.extendedColors
    val palette = LocalGlowPalette.current
    val tint = when (route) {
        RouteKind.SYSTEM -> null
        RouteKind.LOCAL -> palette.local.firstOrNull()
        RouteKind.CLOUD -> palette.cloud.firstOrNull()
    }
    val background = tint?.copy(alpha = 0.16f)?.compositeOver(colors.groupedCell) ?: colors.separator
    Row(
        modifier.background(background, RoundedCornerShape(Radius.pill))
            .padding(horizontal = Tokens.spaceMd, vertical = Tokens.spaceXs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
    ) {
        if (tint != null) Box(Modifier.size(Tokens.spaceSm).background(tint, RoundedCornerShape(Radius.pill)))
        Text(label, color = colors.label, style = AppType.Footnote)
    }
}

@Preview
@Preview(uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun RouteChipPreview() = AiHarnessTheme {
    Surface(color = AppTheme.extendedColors.groupedCell) {
        val labels = routeOptions()
        Row(Modifier.padding(Tokens.spaceLg), horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
            RouteKind.entries.forEachIndexed { index, route -> RouteChip(route, labels[index]) }
        }
    }
}
