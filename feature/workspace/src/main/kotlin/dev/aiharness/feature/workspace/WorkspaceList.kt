package dev.aiharness.feature.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.aiharness.core.ui.components.AppCard
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens

@Composable
internal fun WorkspaceList(modifier: Modifier = Modifier, content: LazyListScope.() -> Unit) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(Tokens.spaceLg),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
        content = content,
    )
}

@Composable
internal fun WorkspaceListCard(
    title: String,
    metadata: String,
    preview: String? = null,
    onOpen: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    val open = if (onOpen == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onOpen)
    AppCard(Modifier.fillMaxWidth().then(open)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(Tokens.spaceMd),
            horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
                Text(title, style = AppType.Headline)
                if (!preview.isNullOrBlank()) {
                    Text(preview, style = AppType.Subhead)
                }
                Text(metadata, style = AppType.Footnote, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (onDelete != null) {
                val label = stringResource(R.string.workspace_delete_item, title)
                TextButton(
                    modifier = Modifier.semantics { contentDescription = label },
                    onClick = onDelete,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(stringResource(R.string.workspace_delete))
                }
            }
        }
    }
}
