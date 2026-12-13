package dev.aiharness.core.ui.components

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.ExtendedColors
import dev.aiharness.core.ui.theme.Radius
import dev.aiharness.core.ui.theme.Tokens

/** 分组样式的惰性列表；每个分组可作为一个列表项。 */
@Composable
fun GroupedList(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(Tokens.spaceLg),
    state: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    val colors = AppTheme.extendedColors
    val background = if (LocalSettingsRowIcon.current != null) MaterialTheme.colorScheme.background else colors.groupedBackground
    LazyColumn(
        modifier = modifier.fillMaxSize().background(background),
        state = state,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceXl),
        content = content,
    )
}

/** 注册分组中的单元格；分隔线只绘制在相邻单元格之间。 */
class GroupedSectionScope internal constructor() {
    internal val rows = mutableListOf<@Composable () -> Unit>()

    fun row(content: @Composable () -> Unit) {
        rows.add(content)
    }
}

/** 圆角分组，支持可选的标题和脚注。 */
@Composable
fun GroupedSection(
    header: String? = null,
    footer: String? = null,
    containerColor: Color = AppTheme.extendedColors.groupedCell,
    content: GroupedSectionScope.() -> Unit,
) {
    val colors = AppTheme.extendedColors
    val settings = LocalSettingsRowIcon.current != null
    val section = GroupedSectionScope().apply(content)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
        if (header != null) {
            Text(
                header,
                modifier = Modifier.padding(horizontal = Tokens.spaceLg).semantics { heading() },
                style = if (settings) AppType.Subhead else AppType.Footnote,
                color = colors.secondaryLabel,
            )
        }
        if (section.rows.isNotEmpty()) {
            val shape = RoundedCornerShape(Radius.md)
            val outline = if (settings) Modifier.border(Dp.Hairline, colors.separator, shape) else Modifier
            Column(Modifier.fillMaxWidth().then(outline).clip(shape).background(containerColor)) {
                section.rows.forEachIndexed { index, row ->
                    if (index > 0) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = if (settings) Tokens.spaceLg + 30.dp + Tokens.spaceSm else Tokens.spaceLg),
                            thickness = Dp.Hairline,
                            color = colors.separator,
                        )
                    }
                    row()
                }
            }
        }
        if (footer != null) {
            Text(
                footer,
                modifier = Modifier.padding(horizontal = Tokens.spaceLg),
                style = AppType.Footnote,
                color = colors.secondaryLabel,
            )
        }
    }
}

/** 导航行。提供 [leadingIcon] 时，用它替换设置页默认的行图标。 */
@Composable
fun NavRow(
    title: String,
    value: String? = null,
    subtitle: String? = null,
    tag: String = title,
    statusIcon: (@Composable () -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val colors = AppTheme.extendedColors
    val stackValue = shouldStackGroupedValue()
    GroupedCell(title, tag, Modifier.clickable(role = Role.Button, onClick = onClick), leadingIcon) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            WithStatusIcon(statusIcon.takeIf { value == null }) {
                Text(title, color = colors.label, style = AppType.Body)
            }
            if (subtitle != null) Text(subtitle, color = colors.secondaryLabel, style = AppType.Footnote)
            if (value != null && stackValue) WithStatusIcon(statusIcon) {
                Text(value, color = colors.secondaryLabel, style = AppType.Subhead)
            }
        }
        if (value != null && !stackValue) WithStatusIcon(statusIcon) { TrailingValue(value) }
        val mirrored = LocalLayoutDirection.current == LayoutDirection.Rtl
        Icon(
            AppIcons.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(Tokens.iconSm).graphicsLayer { if (mirrored) scaleX = -1f },
            tint = colors.tertiaryLabel,
        )
    }
}

/** Inline details use the same cell and settings icon as navigation, but do not push a route. */
@Composable
fun DisclosureRow(title: String, expanded: Boolean, tag: String = title, onChange: (Boolean) -> Unit) {
    val colors = AppTheme.extendedColors
    GroupedCell(title, tag, Modifier.toggleable(value = expanded, role = Role.Button, onValueChange = onChange)) {
        Text(title, Modifier.weight(1f), color = colors.label, style = AppType.Body)
        Icon(
            if (expanded) AppIcons.ChevronUp else AppIcons.ChevronDown,
            contentDescription = null,
            modifier = Modifier.size(Tokens.iconSm),
            tint = colors.tertiaryLabel,
        )
    }
}

/** 只读的名称和值。 */
@Composable
fun ValueRow(title: String, value: String, tag: String = title) {
    val colors = AppTheme.extendedColors
    GroupedCell(title, tag) {
        if (shouldStackGroupedValue()) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, color = colors.label, style = AppType.Body)
                Text(value, color = colors.secondaryLabel, style = AppType.Subhead)
            }
        } else {
            Text(title, Modifier.weight(1f), color = colors.label, style = AppType.Body)
            TrailingValue(value)
        }
    }
}

@Composable
private fun shouldStackGroupedValue(): Boolean = LocalDensity.current.fontScale >= 1.3f ||
    (LocalSettingsRowIcon.current != null && LocalConfiguration.current.screenWidthDp <= 400)

@Composable
private fun TrailingValue(value: String) {
    Text(
        value,
        modifier = Modifier.widthIn(max = 144.dp),
        color = AppTheme.extendedColors.secondaryLabel,
        style = AppType.Subhead,
        textAlign = TextAlign.End,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 开关行；整行提供唯一的切换动作。 */
@Composable
fun GroupedSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    tag: String = title,
    glassStyle: Boolean = false,
) {
    val colors = AppTheme.extendedColors
    GroupedCell(title, tag, Modifier.toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)) {
        Text(title, Modifier.weight(1f), color = if (enabled) colors.label else colors.secondaryLabel, style = AppType.Body)
        if (glassStyle) {
            GlassSwitchIndicator(checked, enabled)
        } else {
            Switch(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                    uncheckedThumbColor = colors.secondaryLabel,
                    uncheckedTrackColor = colors.groupedBackground,
                    uncheckedBorderColor = colors.secondaryLabel,
                ),
            )
        }
    }
}

/** 使用强调色的操作行。 */
@Composable
fun ActionRow(title: String, tag: String = title, onClick: () -> Unit) {
    ClickableLabelRow(title, tag, MaterialTheme.colorScheme.primary, onClick)
}

/** 使用危险色的操作行。 */
@Composable
fun DestructiveRow(title: String, tag: String = title, onClick: () -> Unit) {
    ClickableLabelRow(title, tag, destructiveRowColor(AppTheme.extendedColors), onClick)
}

internal fun destructiveRowColor(colors: ExtendedColors): Color = colors.destructive

/** 标题和可换行的补充说明。 */
@Composable
fun InfoRow(
    title: String,
    text: String,
    tag: String = title,
    titleIcon: (@Composable () -> Unit)? = null,
    textIcon: (@Composable () -> Unit)? = null,
) {
    val colors = AppTheme.extendedColors
    GroupedCell(title, tag) {
        Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
            WithStatusIcon(titleIcon) { Text(title, color = colors.label, style = AppType.Body) }
            WithStatusIcon(textIcon) { Text(text, color = colors.secondaryLabel, style = AppType.Subhead) }
        }
    }
}

@Composable
private fun WithStatusIcon(icon: (@Composable () -> Unit)?, content: @Composable () -> Unit) {
    if (icon == null) content()
    else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
        icon()
        content()
    }
}

@Composable
private fun ClickableLabelRow(title: String, tag: String, color: Color, onClick: () -> Unit) {
    GroupedCell(title, tag, Modifier.clickable(role = Role.Button, onClick = onClick)) {
        Text(title, color = color, style = AppType.Body)
    }
}

@Composable
private fun GroupedCell(
    title: String,
    tag: String,
    modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val icon = if (leadingIcon == null) LocalSettingsRowIcon.current?.invoke(title, tag) else null
    val minHeight = if (icon != null || leadingIcon != null) 52.dp else Tokens.minTouchTarget
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = minHeight)
            .testTag(tag).then(modifier).padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
    ) {
        if (leadingIcon != null) {
            Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) { leadingIcon() }
        } else if (icon != null) {
            SettingsRowIcon(icon)
        }
        content()
    }
}

@Preview
@Preview(uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun GroupedListPreview() = AiHarnessTheme {
    val header = stringResource(R.string.ds_gallery_routing)
    val route = stringResource(R.string.ds_gallery_route)
    val local = stringResource(R.string.ds_route_local)
    val cloud = stringResource(R.string.ds_gallery_allow_cloud)
    val source = stringResource(R.string.ds_gallery_source)
    val description = stringResource(R.string.ds_gallery_route_details)
    val edit = stringResource(R.string.ds_edit)
    val remove = stringResource(R.string.ds_gallery_delete_draft)
    GroupedList {
        item {
            GroupedSection(header = header) {
                row { NavRow(route, local) {} }
                row { ValueRow(source, local) }
                row { GroupedSwitchRow(cloud, true, {}) }
                row { InfoRow(route, description) }
                row { ActionRow(edit) {} }
                row { DestructiveRow(remove) {} }
            }
        }
    }
}
