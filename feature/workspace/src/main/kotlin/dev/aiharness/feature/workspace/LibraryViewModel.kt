package dev.aiharness.feature.workspace

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.data.db.LibraryItemEntity
import dev.aiharness.core.data.repo.LibraryRepository
import dev.aiharness.core.workspace.LibraryHit
import dev.aiharness.core.workspace.WorkspaceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

enum class LibraryError { TITLE_REQUIRED, CONTENT_REQUIRED, IMPORT_FAILED, SEARCH_FAILED, FILE_READ }

data class LibraryUiState(
    val items: List<LibraryItemEntity> = emptyList(),
    val importing: Boolean = false,
    val newTitle: String = "",
    val newContent: String = "",
    val query: String = "",
    val hits: List<LibraryHit> = emptyList(),
    val searching: Boolean = false,
    val lastImportedChunks: Int? = null,
    val error: LibraryError? = null,
)

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val repository: LibraryRepository,
    private val store: WorkspaceStore,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val _state = MutableStateFlow(LibraryUiState())
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                repository.observeAll().collect { items ->
                    _state.update { it.copy(items = items) }
                }
            } catch (_: Exception) {
                _state.update { it.copy(error = LibraryError.IMPORT_FAILED) }
            }
        }
    }

    fun startImport() = _state.update {
        it.copy(importing = true, newTitle = "", newContent = "", error = null, lastImportedChunks = null)
    }

    fun cancelImport() = _state.update { it.copy(importing = false) }

    /** SAF 文件导入：读取 txt/md/docx/pdf 抽文本，预填到导入对话框供用户确认。 */
    fun importFile(uri: Uri) {
        viewModelScope.launch {
            _state.update { it.copy(importing = true, error = null, lastImportedChunks = null) }
            try {
                val name = queryDisplayName(uri)
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                } ?: error("无法读取文件")
                val text = withContext(Dispatchers.IO) {
                    FileTextExtractor.extract(context, name, bytes)
                }
                if (text.isBlank()) error("文件没有可导入的文本")
                val title = name?.substringBeforeLast('.')?.trim()?.ifBlank { null } ?: "导入资料"
                _state.update {
                    it.copy(
                        importing = true,
                        newTitle = title,
                        newContent = text,
                        error = null,
                    )
                }
            } catch (_: Exception) {
                _state.update { it.copy(importing = false, error = LibraryError.FILE_READ) }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()

    fun updateTitle(value: String) = _state.update { it.copy(newTitle = value, error = null) }

    fun updateContent(value: String) = _state.update { it.copy(newContent = value, error = null) }

    fun importText() {
        val title = _state.value.newTitle.trim()
        val content = _state.value.newContent
        if (title.isEmpty()) {
            _state.update { it.copy(error = LibraryError.TITLE_REQUIRED) }
            return
        }
        if (content.isBlank()) {
            _state.update { it.copy(error = LibraryError.CONTENT_REQUIRED) }
            return
        }
        viewModelScope.launch {
            try {
                val result = repository.importText(title, content)
                _state.update {
                    it.copy(
                        importing = false,
                        newTitle = "",
                        newContent = "",
                        lastImportedChunks = result.chunks,
                    )
                }
            } catch (_: Exception) {
                _state.update { it.copy(error = LibraryError.IMPORT_FAILED) }
            }
        }
    }

    fun delete(itemId: String) {
        viewModelScope.launch {
            try {
                repository.delete(itemId)
                _state.update { it.copy(hits = it.hits.filterNot { hit -> hit.itemId == itemId }) }
            } catch (_: Exception) {
                _state.update { it.copy(error = LibraryError.IMPORT_FAILED) }
            }
        }
    }

    fun updateQuery(value: String) = _state.update { it.copy(query = value) }

    fun search() {
        val query = _state.value.query.trim()
        if (query.isEmpty()) {
            _state.update { it.copy(hits = emptyList()) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(searching = true, error = null) }
            try {
                val hits = store.searchLibrary(query, 10)
                _state.update { it.copy(hits = hits, searching = false) }
            } catch (_: Exception) {
                _state.update { it.copy(searching = false, error = LibraryError.SEARCH_FAILED) }
            }
        }
    }
}
