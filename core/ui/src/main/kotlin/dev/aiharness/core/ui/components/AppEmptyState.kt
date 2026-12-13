package dev.aiharness.core.ui.components

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens

/** 带说明及可选操作的空状态。 */
@Composable
fun AppEmptyState(
    icon: ImageVector,
    title: String,
    message: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val colors = AppTheme.extendedColors
    Column(
        Modifier.fillMaxWidth().padding(Tokens.spaceXxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
    ) {
        Icon(icon, contentDescription = null, Modifier.size(Tokens.spaceXxl), tint = colors.tertiaryLabel)
        Text(title, Modifier.semantics { heading() }, color = colors.label, style = AppType.Headline, textAlign = TextAlign.Center)
        if (message != null) {
            Text(message, color = colors.secondaryLabel, style = AppType.Subhead, textAlign = TextAlign.Center)
        }
        if (actionLabel != null && onAction != null) {
            AppButton(actionLabel, onAction, AppButtonStyle.Tinted, tag = "app-empty-state-action")
        }
    }
}

@Preview(widthDp = 320)
@Preview(widthDp = 320, uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun AppEmptyStatePreview() = AiHarnessTheme {
    Surface(color = AppTheme.extendedColors.groupedBackground) {
        AppEmptyState(
            AppIcons.Folder,
            stringResource(R.string.ds_gallery_empty_title),
            stringResource(R.string.ds_gallery_empty_message),
            stringResource(R.string.ds_gallery_new_draft),
            {},
        )
    }
}
