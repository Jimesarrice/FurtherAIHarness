package dev.aiharness.feature.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.workspace.WorkspaceDoc
import dev.aiharness.core.workspace.WorkspaceStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class WorkspaceError { TITLE_REQUIRED, LOAD_FAILED, SAVE_FAILED }

data class WorkspaceUiState(
    val docs: List<WorkspaceDoc> = emptyList(),
    val loading: Boolean = false,
    val creating: Boolean = false,
    val newTitle: String = "",
    val error: WorkspaceError? = null,
)

@HiltViewModel
class WorkspaceViewModel @Inject constructor(
    private val store: WorkspaceStore,
) : ViewModel() {

    private val _state = MutableStateFlow(WorkspaceUiState())
    val state: StateFlow<WorkspaceUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                val docs = store.listDocs()
                _state.update { it.copy(docs = docs, loading = false) }
            } catch (_: Exception) {
                _state.update { it.copy(loading = false, error = WorkspaceError.LOAD_FAILED) }
            }
        }
    }

    fun startCreate() = _state.update { it.copy(creating = true, newTitle = "", error = null) }

    fun updateNewTitle(value: String) = _state.update { it.copy(newTitle = value, error = null) }

    fun cancelCreate() = _state.update { it.copy(creating = false, newTitle = "") }

    fun create(onCreated: (String) -> Unit) {
        val title = _state.value.newTitle.trim()
        if (title.isEmpty()) {
            _state.update { it.copy(error = WorkspaceError.TITLE_REQUIRED) }
            return
        }
        viewModelScope.launch {
            try {
                val doc = store.writeDoc(title, "# $title\n\n")
                _state.update { it.copy(creating = false, newTitle = "") }
                refresh()
                onCreated(doc.id)
            } catch (_: Exception) {
                _state.update { it.copy(error = WorkspaceError.SAVE_FAILED) }
            }
        }
    }

    fun delete(doc: WorkspaceDoc) {
        viewModelScope.launch {
            try {
                store.deleteDoc(doc.id)
                refresh()
            } catch (_: Exception) {
                _state.update { it.copy(error = WorkspaceError.SAVE_FAILED) }
            }
        }
    }

    fun clearError() = _state.update { it.copy(error = null) }
}
