package dev.aiharness.feature.providers

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.SwitchRow
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import java.util.Locale

@Composable
fun DeepSeekToolsScreen(
    modifier: Modifier = Modifier,
    viewModel: DeepSeekToolsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(viewModel::pickFile)
    }
    DeepSeekToolsContent(
        state = state,
        actions = DeepSeekToolsActions(
            refreshBalance = viewModel::refreshBalance,
            updateSearchQuery = viewModel::updateSearchQuery,
            updateSearchCount = viewModel::updateSearchCount,
            setNeedContent = viewModel::setNeedContent,
            search = viewModel::search,
            summarizeSearch = viewModel::summarizeSearch,
            updateFetchUrl = viewModel::updateFetchUrl,
            fetch = { viewModel.fetch() },
            fetchResult = viewModel::fetch,
            pickFile = {
                picker.launch(
                    arrayOf(
                        "application/pdf",
                        "application/msword",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        "application/vnd.ms-powerpoint",
                        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                        "application/vnd.ms-excel",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                        "image/*",
                        "text/*",
                        "application/json",
                    )
                )
            },
            setRichLayout = viewModel::setRichLayout,
            updateQuestion = viewModel::updateQuestion,
            uploadAndAnalyze = viewModel::uploadAndAnalyze,
            extractText = viewModel::extractText,
            refreshFiles = viewModel::refreshFiles,
            deleteFile = viewModel::deleteFile,
        ),
        modifier = modifier,
    )
}

internal data class DeepSeekToolsActions(
    val refreshBalance: () -> Unit,
    val updateSearchQuery: (String) -> Unit,
    val updateSearchCount: (String) -> Unit,
    val setNeedContent: (Boolean) -> Unit,
    val search: () -> Unit,
    val summarizeSearch: () -> Unit,
    val updateFetchUrl: (String) -> Unit,
    val fetch: () -> Unit,
    val fetchResult: (String) -> Unit,
    val pickFile: () -> Unit,
    val setRichLayout: (Boolean) -> Unit,
    val updateQuestion: (String) -> Unit,
    val uploadAndAnalyze: () -> Unit,
    val extractText: () -> Unit,
    val refreshFiles: () -> Unit,
    val deleteFile: (String) -> Unit,
)

@Composable
internal fun DeepSeekToolsContent(
    state: DeepSeekToolsState,
    actions: DeepSeekToolsActions,
    modifier: Modifier = Modifier,
) {
    GroupedList(modifier.imePadding()) {
        item(key = "provider") { ProviderSection(state, actions.refreshBalance) }
        if (state.provider != null) {
            item(key = "search") { SearchSection(state, actions) }
            item(key = "fetch") { FetchSection(state, actions) }
            item(key = "analysis") { FileAnalysisSection(state, actions) }
            item(key = "files") { RemoteFilesSection(state, actions) }
        }
    }
}

@Composable
private fun ProviderSection(state: DeepSeekToolsState, onRefresh: () -> Unit) {
    GroupedSection(header = stringResource(R.string.deepseek_tools_provider_section)) {
        row {
            ToolCell {
                if (state.loading) ToolProgress(stringResource(R.string.deepseek_tools_loading))
                state.provider?.let { provider ->
                    Text(provider.name, style = AppType.Headline, color = AppTheme.extendedColors.label)
                    state.balance?.let {
                        Text(
                            stringResource(R.string.deepseek_tools_balance, it.label),
                            style = AppType.Subhead,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    AppButton(
                        stringResource(R.string.deepseek_tools_refresh), onRefresh, AppButtonStyle.Plain,
                        tag = "deepseek-refresh-balance",
                    )
                }
                // Balance, file-list and delete failures share this screen-level error in the ViewModel.
                state.error?.let { ToolError(it) }
                if (!state.loading && state.provider == null) {
                    ToolDetail(stringResource(R.string.deepseek_tools_no_provider))
                }
            }
        }
    }
}

@Composable
private fun SearchSection(state: DeepSeekToolsState, actions: DeepSeekToolsActions) {
    GroupedSection(header = stringResource(R.string.deepseek_tools_search)) {
        row {
            ToolCell {
                AppTextField(
                    value = state.searchQuery,
                    onValueChange = actions.updateSearchQuery,
                    label = { Text(stringResource(R.string.deepseek_tools_query)) },
                    supportingText = { Text(stringResource(R.string.deepseek_tools_search_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                AppTextField(
                    value = state.searchCount,
                    onValueChange = actions.updateSearchCount,
                    label = { Text(stringResource(R.string.deepseek_tools_count)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        row {
            SwitchRow(stringResource(R.string.deepseek_tools_need_content), state.needContent, actions.setNeedContent)
        }
        row {
            ToolCell {
                ToolActionRow {
                    AppButton(
                        stringResource(R.string.deepseek_tools_search_action), actions.search, AppButtonStyle.Filled,
                        enabled = !state.searching,
                    )
                    AppButton(
                        stringResource(R.string.deepseek_tools_summarize), actions.summarizeSearch, AppButtonStyle.Plain,
                        enabled = !state.summarizing && state.searchResults.isNotEmpty(),
                    )
                }
                if (state.searching) ToolProgress(stringResource(R.string.deepseek_tools_searching))
                state.searchError?.let { ToolError(it) }
            }
        }
        state.searchResults.forEach { result ->
            row { SearchResultCell(result, actions.fetchResult) }
        }
        state.searchAnswer?.let { answer -> row { AnswerCell(answer) } }
    }
}

@Composable
private fun SearchResultCell(result: SearchResultUi, onFetch: (String) -> Unit) {
    ToolCell {
        Text(result.title, style = AppType.Headline, color = AppTheme.extendedColors.label)
        ToolDetail(
            stringResource(
                R.string.deepseek_tools_result_meta,
                result.siteName ?: result.url,
                result.score?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "-",
                result.authority ?: -1,
            ),
        )
        if (result.snippet.isNotBlank()) Text(result.snippet, style = AppType.Subhead)
        if (result.summary.isNotBlank()) ToolDetail(result.summary)
        AppButton(
            stringResource(R.string.deepseek_tools_fetch_result), { onFetch(result.url) }, AppButtonStyle.Plain,
        )
    }
}

@Composable
private fun FetchSection(state: DeepSeekToolsState, actions: DeepSeekToolsActions) {
    GroupedSection(header = stringResource(R.string.deepseek_tools_fetch_section)) {
        row {
            ToolCell {
                AppTextField(
                    value = state.fetchUrl,
                    onValueChange = actions.updateFetchUrl,
                    label = { Text(stringResource(R.string.deepseek_tools_url_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                AppButton(
                    stringResource(R.string.deepseek_tools_fetch_action), actions.fetch, AppButtonStyle.Filled,
                    enabled = !state.fetching,
                )
                state.fetchError?.let { ToolError(it) }
            }
        }
        state.fetchedPage?.let { page ->
            row {
                ToolCell {
                    Text(page.title, style = AppType.Headline, color = AppTheme.extendedColors.label)
                    Text(page.content, style = AppType.Subhead)
                }
            }
        }
    }
}

@Composable
private fun FileAnalysisSection(state: DeepSeekToolsState, actions: DeepSeekToolsActions) {
    GroupedSection(header = stringResource(R.string.deepseek_tools_file_section)) {
        row {
            ToolCell {
                AppButton(stringResource(R.string.deepseek_tools_pick), actions.pickFile, AppButtonStyle.Filled)
                state.pickedFile?.let {
                    ToolDetail(stringResource(R.string.deepseek_tools_file_info, it.name, formatBytes(it.bytes)))
                }
            }
        }
        row { SwitchRow(stringResource(R.string.deepseek_tools_rich), state.richLayout, actions.setRichLayout) }
        row {
            ToolCell {
                AppTextField(
                    value = state.question,
                    onValueChange = actions.updateQuestion,
                    label = { Text(stringResource(R.string.deepseek_tools_question)) },
                    // Keep a long question editable within the IME-reduced viewport.
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                ToolActionRow {
                    AppButton(
                        stringResource(R.string.deepseek_tools_analyze), actions.uploadAndAnalyze, AppButtonStyle.Filled,
                        enabled = !state.uploading && state.pickedFile != null,
                    )
                    AppButton(
                        stringResource(R.string.deepseek_tools_ocr), actions.extractText, AppButtonStyle.Plain,
                        enabled = !state.ocrLoading && state.pickedFile != null,
                    )
                }
                if (state.uploading) ToolProgress(stringResource(R.string.deepseek_tools_working))
                if (state.ocrLoading) ToolProgress(stringResource(R.string.deepseek_tools_extracting))
                state.uploadedFileId?.let { ToolDetail(stringResource(R.string.deepseek_tools_file_id, it)) }
                state.analysisError?.let { ToolError(it) }
            }
        }
        state.analysisAnswer?.let { answer -> row { AnswerCell(answer) } }
        if (state.ocrPages.isNotEmpty()) {
            row {
                ToolCell {
                    ToolResultLabel(stringResource(R.string.deepseek_tools_ocr_pages))
                    state.ocrPages.forEachIndexed { index, page ->
                        ToolDetail(stringResource(R.string.deepseek_tools_page, index + 1))
                        Text(page.ifBlank { "—" }, style = AppType.Subhead)
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteFilesSection(state: DeepSeekToolsState, actions: DeepSeekToolsActions) {
    GroupedSection(header = stringResource(R.string.deepseek_tools_files)) {
        row {
            ToolCell {
                AppButton(
                    stringResource(R.string.deepseek_tools_refresh), actions.refreshFiles, AppButtonStyle.Plain,
                    enabled = !state.filesLoading,
                    tag = "deepseek-refresh-files",
                )
                if (state.files.isEmpty()) ToolDetail(stringResource(R.string.deepseek_tools_files_empty))
            }
        }
        state.files.forEach { file ->
            row {
                ToolCell {
                    Text(file.filename, style = AppType.Body, color = AppTheme.extendedColors.label)
                    ToolDetail(
                        "${formatBytes(file.bytes)} · " + stringResource(R.string.deepseek_tools_purpose, file.purpose),
                    )
                    AppButton(
                        stringResource(R.string.deepseek_tools_delete), { actions.deleteFile(file.id) },
                        AppButtonStyle.Destructive, tag = "deepseek-delete-${file.id}",
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolCell(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceMd),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        content = content,
    )
}

@Composable
private fun ToolActionRow(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
        content = content,
    )
}

@Composable
private fun ToolProgress(label: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(modifier = Modifier.size(Tokens.iconSm), strokeWidth = 2.dp)
        ToolDetail(label)
    }
}

@Composable
private fun AnswerCell(answer: String) {
    ToolCell {
        ToolResultLabel(stringResource(R.string.deepseek_tools_answer))
        Text(answer, style = AppType.Body)
    }
}

@Composable
private fun ToolResultLabel(label: String) {
    Text(label, style = AppType.Headline, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun ToolDetail(detail: String) {
    Text(detail, style = AppType.Footnote, color = AppTheme.extendedColors.secondaryLabel)
}

@Composable
private fun ToolError(error: String) {
    Text(
        stringResource(R.string.deepseek_tools_error, error),
        style = AppType.Footnote,
        color = MaterialTheme.colorScheme.error,
    )
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0)
    bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.0f MB", bytes / 1048576.0)
    bytes >= 1024 -> String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}
