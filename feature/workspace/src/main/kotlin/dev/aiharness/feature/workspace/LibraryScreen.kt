package dev.aiharness.feature.workspace

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.data.db.LibraryItemEntity
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppButton as Button
import dev.aiharness.core.ui.components.AppTextField as OutlinedTextField
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.core.workspace.LibraryHit

@Composable
fun LibraryTab(
    modifier: Modifier = Modifier,
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var pendingDelete by remember { mutableStateOf<LibraryItemEntity?>(null) }
    val fileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let(viewModel::importFile)
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        ) {
            OutlinedTextField(
                value = state.query,
                onValueChange = viewModel::updateQuery,
                placeholder = { Text(stringResource(R.string.library_search_hint)) },
                singleLine = true,
                modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { viewModel.search() }),
            )
            Button(onClick = viewModel::search, enabled = !state.searching) {
                Text(stringResource(R.string.library_search))
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = {
                fileLauncher.launch(
                    arrayOf(
                        "text/*",
                        "application/pdf",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    )
                )
            }) {
                Text(stringResource(R.string.library_import_file))
            }
            TextButton(onClick = viewModel::startImport) {
                Text(stringResource(R.string.library_import))
            }
        }

        state.error?.let {
            Text(
                text = libraryErrorText(it),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs),
            )
        }
        state.lastImportedChunks?.let {
            Text(
                text = stringResource(R.string.library_imported, it),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs),
            )
        }

        if (state.hits.isNotEmpty()) {
            Text(
                text = stringResource(R.string.library_hits, state.hits.size),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs),
            )
            WorkspaceList(modifier = Modifier.weight(1f)) {
                items(state.hits) { hit ->
                    HitCard(hit)
                }
            }
        } else if (state.items.isEmpty()) {
            Text(
                text = stringResource(R.string.library_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Tokens.spaceLg),
            )
        } else {
            Text(
                text = stringResource(R.string.library_items, state.items.size),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs),
            )
            WorkspaceList(modifier = Modifier.weight(1f)) {
                items(state.items, key = { it.id }) { item ->
                    LibraryItemCard(item = item, onDelete = { pendingDelete = item })
                }
            }
        }
    }

    if (state.importing) {
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            onDismissRequest = viewModel::cancelImport,
            title = { Text(stringResource(R.string.library_import_title)) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                ) {
                    OutlinedTextField(
                        value = state.newTitle,
                        onValueChange = viewModel::updateTitle,
                        label = { Text(stringResource(R.string.library_title_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = state.newContent,
                        onValueChange = viewModel::updateContent,
                        label = { Text(stringResource(R.string.library_content_hint)) },
                        minLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = viewModel::importText) {
                    Text(stringResource(R.string.library_import_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelImport) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }

    pendingDelete?.let { item ->
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.library_delete_title)) },
            text = { Text(stringResource(R.string.library_delete_message, item.title)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(item.id)
                    pendingDelete = null
                }) { Text(stringResource(R.string.workspace_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun LibraryItemCard(item: LibraryItemEntity, onDelete: () -> Unit) {
    WorkspaceListCard(
        title = item.title,
        metadata = "${item.type} · ${item.uri.ifBlank { stringResource(R.string.library_local) }}",
        onDelete = onDelete,
    )
}

@Composable
private fun HitCard(hit: LibraryHit) {
    WorkspaceListCard(
        title = hit.title,
        metadata = stringResource(R.string.library_hit_source_score, hit.itemId, hit.score),
        preview = hit.snippet,
    )
}

@Composable
private fun libraryErrorText(error: LibraryError): String = stringResource(
    when (error) {
        LibraryError.TITLE_REQUIRED -> R.string.library_error_title
        LibraryError.CONTENT_REQUIRED -> R.string.library_error_content
        LibraryError.IMPORT_FAILED -> R.string.library_error_import
        LibraryError.SEARCH_FAILED -> R.string.library_error_search
        LibraryError.FILE_READ -> R.string.library_error_file
    }
)
