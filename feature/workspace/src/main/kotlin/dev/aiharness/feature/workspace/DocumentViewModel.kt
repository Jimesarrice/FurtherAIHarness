package dev.aiharness.feature.workspace

import androidx.lifecycle.SavedStateHandle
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

enum class DocumentError { CONTENT_EMPTY, LOAD_FAILED, SAVE_FAILED, AI_FAILED }

data class DocumentUiState(
    val doc: WorkspaceDoc? = null,
    val content: String = "",
    val loading: Boolean = false,
    val saving: Boolean = false,
    val aiRunning: Boolean = false,
    val pendingPolished: String? = null,
    val savedVersion: Int = 0,
    val error: DocumentError? = null,
)

@HiltViewModel
class DocumentViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val store: WorkspaceStore,
    private val aiRunner: DocumentAiRunner,
) : ViewModel() {

    val documentId: String = savedStateHandle.get<String>("documentId").orEmpty()

    private var polishSource: String? = null
    private val _state = MutableStateFlow(DocumentUiState())
    val state: StateFlow<DocumentUiState> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        if (documentId.isBlank()) {
            _state.update { it.copy(error = DocumentError.LOAD_FAILED) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                val doc = store.readDoc(documentId)
                _state.update {
                    it.copy(
                        doc = doc,
                        content = doc?.content.orEmpty(),
                        savedVersion = doc?.version ?: 0,
                        loading = false,
                        error = if (doc == null) DocumentError.LOAD_FAILED else null,
                    )
                }
            } catch (_: Exception) {
                _state.update { it.copy(loading = false, error = DocumentError.LOAD_FAILED) }
            }
        }
    }

    fun updateContent(value: String) = _state.update { it.copy(content = value, error = null) }

    fun save() {
        if (_state.value.saving || _state.value.loading) return
        val content = _state.value.content
        if (content.isBlank()) {
            _state.update { it.copy(error = DocumentError.CONTENT_EMPTY) }
            return
        }
        _state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            try {
                val updated = store.editDoc(documentId, content)
                _state.update {
                    if (updated == null) {
                        it.copy(saving = false, error = DocumentError.SAVE_FAILED)
                    } else {
                        it.copy(
                            doc = updated,
                            // Keep text typed while the save was in flight.
                            content = if (it.content == content) updated.content else it.content,
                            savedVersion = updated.version,
                            saving = false,
                        )
                    }
                }
            } catch (_: Exception) {
                _state.update { it.copy(saving = false, error = DocumentError.SAVE_FAILED) }
            }
        }
    }

    fun continueWriting() {
        if (_state.value.aiRunning) return
        val content = _state.value.content
        if (content.isBlank()) {
            _state.update { it.copy(error = DocumentError.CONTENT_EMPTY) }
            return
        }
        _state.update { it.copy(aiRunning = true, error = null) }
        viewModelScope.launch {
            try {
                val addition = aiRunner.generate(
                    "请续写以下文档，保持原有风格与 Markdown 结构，只输出续写部分，不要重复原文：\n\n" +
                        content.takeLast(6000)
                ).trim()
                val current = _state.value.content
                val joined = when {
                    current.isEmpty() -> addition
                    current.endsWith("\n") -> current + addition
                    else -> current + "\n\n" + addition
                }
                _state.update { it.copy(content = joined, aiRunning = false) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(aiRunning = false, error = DocumentError.AI_FAILED)
                }
            }
        }
    }

    fun polish() {
        if (_state.value.aiRunning) return
        val content = _state.value.content
        if (content.isBlank()) {
            _state.update { it.copy(error = DocumentError.CONTENT_EMPTY) }
            return
        }
        _state.update { it.copy(aiRunning = true, error = null) }
        viewModelScope.launch {
            try {
                val polished = aiRunner.generate(
                    "请润色以下 Markdown 文档，保持事实、结构与链接不变，只输出润色后的全文：\n\n" +
                        content
                ).trim()
                check(polished.isNotBlank()) { "Empty polish result" }
                polishSource = content
                _state.update { it.copy(aiRunning = false, pendingPolished = polished) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(aiRunning = false, error = DocumentError.AI_FAILED)
                }
            }
        }
    }

    fun applyPolished() {
        val polished = _state.value.pendingPolished ?: return
        if (_state.value.content != polishSource) {
            _state.update { it.copy(pendingPolished = null, error = DocumentError.AI_FAILED) }
        } else {
            _state.update { it.copy(content = polished, pendingPolished = null) }
        }
        polishSource = null
    }

    fun discardPolished() = _state.update { it.copy(pendingPolished = null) }

    fun clearError() = _state.update { it.copy(error = null) }
}
