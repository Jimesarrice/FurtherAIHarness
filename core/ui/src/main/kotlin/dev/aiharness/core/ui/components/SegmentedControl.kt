package dev.aiharness.core.ui.components

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.LayoutDirection
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.ui.theme.Motion
import dev.aiharness.core.ui.theme.Radius
import dev.aiharness.core.ui.theme.Tokens

/** 胶囊分段选择器；由调用方持有选中项。 */
@Composable
fun SegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    tag: String = "segmented-control",
) {
    if (options.isEmpty()) return
    val hasSelection = selectedIndex in options.indices
    val target = selectedIndex.coerceIn(options.indices).toFloat()
    val position = if (LocalReducedMotion.current || !hasSelection) target else {
        animateFloatAsState(target, Motion.springDefault(), label = "segment-indicator").value
    }
    val colors = AppTheme.extendedColors
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.pill)).background(colors.separator)
            .padding(Tokens.spaceXs)
            .drawBehind {
                if (hasSelection) {
                    val width = size.width / options.size
                    val logicalIndex = position.coerceIn(0f, options.lastIndex.toFloat())
                    val index = if (layoutDirection == LayoutDirection.Ltr) logicalIndex else options.lastIndex - logicalIndex
                    drawRoundRect(
                        color = colors.groupedCell,
                        topLeft = Offset(width * index, 0f),
                        size = Size(width, size.height),
                        cornerRadius = CornerRadius(size.height / 2f),
                    )
                }
            }
            .selectableGroup().testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { index, option ->
            val selected = index == selectedIndex
            Box(
                Modifier.weight(1f).heightIn(min = Tokens.minTouchTarget)
                    .clip(RoundedCornerShape(Radius.pill))
                    .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(index) })
                    .testTag("$tag-$index")
                    .padding(horizontal = Tokens.spaceSm, vertical = Tokens.spaceXs),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    option,
                    style = if (selected) AppType.Subhead.copy(fontWeight = AppType.Headline.fontWeight) else AppType.Subhead,
                    color = if (selected) colors.label else colors.secondaryLabel,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Preview(widthDp = 320)
@Preview(widthDp = 320, uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun SegmentedControlPreview() = AiHarnessTheme {
    Surface(color = AppTheme.extendedColors.groupedBackground) {
        SegmentedControl(
            routeOptions(),
            selectedIndex = 1,
            onSelect = {},
            modifier = Modifier.padding(Tokens.spaceLg),
        )
    }
}

@Composable
internal fun routeOptions(): List<String> = listOf(
    stringResource(R.string.ds_route_system),
    stringResource(R.string.ds_route_local),
    stringResource(R.string.ds_route_cloud),
)
