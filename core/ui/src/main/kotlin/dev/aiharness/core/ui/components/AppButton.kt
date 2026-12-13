package dev.aiharness.core.ui.components

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.graphics.vector.ImageVector
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Radius
import dev.aiharness.core.ui.theme.Tokens

/** 2.0 按钮样式；与旧版内容槽按钮并存。 */
enum class AppButtonStyle { Filled, Tinted, Plain, Destructive }

/** 带文字和可选前置图标的统一操作按钮。 */
@Composable
fun AppButton(
    text: String,
    onClick: () -> Unit,
    style: AppButtonStyle,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    tag: String = text,
) {
    val scheme = MaterialTheme.colorScheme
    val colors = AppTheme.extendedColors
    val (background, foreground) = when (style) {
        AppButtonStyle.Filled -> scheme.primary to scheme.onPrimary
        AppButtonStyle.Tinted -> scheme.primaryContainer to scheme.onPrimaryContainer
        AppButtonStyle.Plain -> Color.Transparent to scheme.primary
        AppButtonStyle.Destructive -> colors.destructive to scheme.onError
    }
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = Tokens.minTouchTarget).testTag(tag),
        enabled = enabled,
        shape = RoundedCornerShape(Radius.pill),
        elevation = null,
        colors = ButtonDefaults.buttonColors(
            containerColor = background,
            contentColor = foreground,
            disabledContainerColor = if (style == AppButtonStyle.Plain) Color.Transparent
            else colors.separator,
            disabledContentColor = colors.tertiaryLabel,
        ),
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(Tokens.iconSm))
            Spacer(Modifier.size(Tokens.spaceSm))
        }
        Text(text, style = AppType.Headline)
    }
}

@Preview
@Preview(uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun AppButtonPreview() = AiHarnessTheme {
    Surface(color = AppTheme.extendedColors.groupedCell) {
        Column(Modifier.padding(Tokens.spaceLg), verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
            AppButton(stringResource(R.string.ds_confirm), {}, AppButtonStyle.Filled, leadingIcon = AppIcons.Folder)
            AppButton(stringResource(R.string.ds_edit), {}, AppButtonStyle.Tinted)
            AppButton(stringResource(R.string.ds_cancel), {}, AppButtonStyle.Plain)
            AppButton(stringResource(R.string.ds_gallery_delete_draft), {}, AppButtonStyle.Destructive)
        }
    }
}
