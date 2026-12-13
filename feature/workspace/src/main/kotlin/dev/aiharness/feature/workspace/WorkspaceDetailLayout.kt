package dev.aiharness.feature.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens

/** The actions and the body take separate space, including when the IME resizes the page. */
@Composable
internal fun WorkspaceDetailLayout(
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit,
    footer: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    Column(
        modifier.fillMaxSize()
            // The app scaffold already reserves the navigation bar space.
            .consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
            .imePadding(),
    ) {
        Box(Modifier.weight(1f).fillMaxWidth()) { content() }
        Surface(Modifier.fillMaxWidth().testTag("workspace-detail-actions")) {
            Column {
                HorizontalDivider(thickness = Dp.Hairline, color = AppTheme.extendedColors.separator)
                footer()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceSm, vertical = Tokens.spaceXs),
                    verticalAlignment = Alignment.CenterVertically,
                    content = actions,
                )
            }
        }
    }
}

@Composable
internal fun DetailAction(
    label: String,
    icon: Painter,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = Tokens.minTouchTarget),
        enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.textButtonColors(
            contentColor = if (primary) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        contentPadding = PaddingValues(vertical = Tokens.spaceXs),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(Tokens.iconMd))
            Text(label, style = AppType.Caption, textAlign = TextAlign.Center)
        }
    }
}

@Composable
internal fun DetailProgress(label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
    ) {
        CircularProgressIndicator(Modifier.size(Tokens.iconSm), strokeWidth = Tokens.spaceXs / 2)
        Text(label, style = AppType.Footnote, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
