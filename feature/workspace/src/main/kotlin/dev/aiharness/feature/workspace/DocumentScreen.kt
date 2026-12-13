package dev.aiharness.feature.workspace

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.markdown.markdownPlainText
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 文档编辑器。公开签名由 app 组装层依赖，不要改。 */
@Composable
fun DocumentScreen(
    documentId: String,
    modifier: Modifier = Modifier,
    viewModel: DocumentViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val exportSuccess = stringResource(R.string.document_export_success)
    val exportFailed = stringResource(R.string.document_export_failed)
    fun export(uri: Uri, content: () -> ByteArray) {
        scope.launch {
            val success = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = content()
                    context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: error("Cannot open export destination")
                }.isSuccess
            }
            Toast.makeText(context, if (success) exportSuccess else exportFailed, Toast.LENGTH_SHORT).show()
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val content = viewModel.state.value.content
        export(uri) { content.toByteArray(Charsets.UTF_8) }
    }
    val exportTxtLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val content = viewModel.state.value.content
        export(uri) { markdownPlainText(content).toByteArray(Charsets.UTF_8) }
    }
    val exportDocxLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        )
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val content = viewModel.state.value.content
        export(uri) { SimpleDocxWriter.write(content) }
    }
    val exportPdfLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val current = viewModel.state.value
        export(uri) { SimplePdfWriter.write(current.doc?.title ?: "document", current.content) }
    }

    DocumentDetailContent(
        documentId = documentId,
        state = state,
        actions = DocumentDetailActions(
            onContentChange = viewModel::updateContent,
            onSave = viewModel::save,
            onExport = { format, filename ->
                when (format) {
                    DocumentExport.MD -> exportLauncher.launch(filename)
                    DocumentExport.TXT -> exportTxtLauncher.launch(filename)
                    DocumentExport.DOCX -> exportDocxLauncher.launch(filename)
                    DocumentExport.PDF -> exportPdfLauncher.launch(filename)
                }
            },
            onContinue = viewModel::continueWriting,
            onPolish = viewModel::polish,
            onApplyPolished = viewModel::applyPolished,
            onCancelPolished = viewModel::discardPolished,
        ),
        modifier = modifier,
    )
}

internal enum class DocumentExport(@StringRes val label: Int, val extension: String) {
    MD(R.string.document_export, "md"),
    TXT(R.string.document_export_txt, "txt"),
    DOCX(R.string.document_export_docx, "docx"),
    PDF(R.string.document_export_pdf, "pdf"),
}

internal class DocumentDetailActions(
    val onContentChange: (String) -> Unit,
    val onSave: () -> Unit,
    val onExport: (DocumentExport, String) -> Unit,
    val onContinue: () -> Unit,
    val onPolish: () -> Unit,
    val onApplyPolished: () -> Unit,
    val onCancelPolished: () -> Unit,
)

@Composable
internal fun DocumentDetailContent(
    documentId: String,
    state: DocumentUiState,
    actions: DocumentDetailActions,
    modifier: Modifier = Modifier,
) {
    var preview by rememberSaveable(documentId) { mutableStateOf(true) }
    WorkspaceDetailLayout(
        modifier = modifier,
        actions = {
            DetailAction(
                label = stringResource(R.string.document_save),
                icon = rememberVectorPainter(AppIcons.Check),
                onClick = actions.onSave,
                modifier = Modifier.weight(1f),
                enabled = !state.loading && !state.saving,
                primary = true,
            )
            DetailAction(
                label = stringResource(if (preview) R.string.document_edit else R.string.document_preview),
                icon = painterResource(if (preview) R.drawable.ic_document_edit else R.drawable.ic_document_preview),
                onClick = { preview = !preview },
                modifier = Modifier.weight(1f),
            )
            DocumentActionMenu(
                label = stringResource(R.string.document_export_menu),
                icon = painterResource(R.drawable.ic_document_export),
                entries = DocumentExport.entries.map { format ->
                    MenuAction(format.label) {
                        val safeName = (state.doc?.title ?: "document").removeSuffix(".md")
                            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                        actions.onExport(format, "$safeName.${format.extension}")
                    }
                },
                modifier = Modifier.weight(1f),
            )
            DocumentActionMenu(
                label = stringResource(R.string.document_ai_menu),
                icon = rememberVectorPainter(AppIcons.Assistant),
                entries = listOf(
                    MenuAction(R.string.document_ai_continue, actions.onContinue),
                    MenuAction(R.string.document_ai_polish, actions.onPolish),
                ),
                modifier = Modifier.weight(1f),
                enabled = !state.aiRunning,
            )
        },
    ) {
        when {
            state.loading -> Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Tokens.spaceLg),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
            ) {
                DocumentHeader(documentId, state)
                DetailProgress(stringResource(R.string.document_loading))
            }
            preview -> MarkdownDocumentPreview(state.content, Modifier.fillMaxSize()) {
                DocumentHeader(documentId, state)
            }
            else -> BoxWithConstraints(Modifier.fillMaxSize()) {
                val headerHeight = maxHeight / 2
                Column(
                    Modifier.fillMaxSize().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
                    verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                ) {
                    // A tall status block must not squeeze out the editor when the keyboard opens.
                    Box(Modifier.heightIn(max = headerHeight).verticalScroll(rememberScrollState())) {
                        DocumentHeader(documentId, state)
                    }
                    val editorLabel = stringResource(R.string.document_editor_label)
                    AppTextField(
                        value = state.content,
                        onValueChange = actions.onContentChange,
                        modifier = Modifier.fillMaxWidth().weight(1f).testTag("document-editor")
                            .semantics { contentDescription = editorLabel },
                        placeholder = { Text(stringResource(R.string.document_content_hint)) },
                        textStyle = AppType.Callout,
                    )
                }
            }
        }
    }

    state.pendingPolished?.let { polished ->
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            onDismissRequest = actions.onCancelPolished,
            title = { Text(stringResource(R.string.document_polish_title)) },
            text = {
                Text(
                    text = polished.take(4000),
                    modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = actions.onApplyPolished) {
                    Text(stringResource(R.string.document_polish_apply))
                }
            },
            dismissButton = {
                TextButton(onClick = actions.onCancelPolished) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun DocumentHeader(documentId: String, state: DocumentUiState) {
    Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
        Text(
            text = (state.doc?.title ?: documentId).removeSuffix(".md") + ".md",
            modifier = Modifier.semantics { heading() },
            style = AppType.Title3,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = stringResource(R.string.document_version, state.savedVersion),
            style = AppType.Footnote,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (state.saving) DetailProgress(stringResource(R.string.document_saving))
        if (state.aiRunning) DetailProgress(stringResource(R.string.document_ai_running))
        state.error?.let {
            Text(documentErrorText(it), style = AppType.Footnote, color = MaterialTheme.colorScheme.error)
        }
    }
}

private class MenuAction(@StringRes val label: Int, val onClick: () -> Unit)

@Composable
private fun DocumentActionMenu(
    label: String,
    icon: Painter,
    entries: List<MenuAction>,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        DetailAction(label, icon, { expanded = true }, Modifier.fillMaxWidth(), enabled = enabled)
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            entries.forEach { entry ->
                DropdownMenuItem(
                    text = { Text(stringResource(entry.label), style = AppType.Callout) },
                    enabled = enabled,
                    onClick = {
                        expanded = false
                        entry.onClick()
                    },
                )
            }
        }
    }
}

@Composable
private fun documentErrorText(error: DocumentError): String = stringResource(
    when (error) {
        DocumentError.CONTENT_EMPTY -> R.string.document_error_empty
        DocumentError.LOAD_FAILED -> R.string.document_error_load
        DocumentError.SAVE_FAILED -> R.string.document_error_save
        DocumentError.AI_FAILED -> R.string.document_ai_failed
    }
)
