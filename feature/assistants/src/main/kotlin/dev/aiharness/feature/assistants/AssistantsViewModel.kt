package dev.aiharness.feature.assistants

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.data.db.AssistantEntity
import dev.aiharness.core.data.repo.AssistantRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject

enum class AssistantError {
    NAME_REQUIRED,
    PROMPT_REQUIRED,
    CONTEXT_INVALID,
    LOAD_FAILED,
    SAVE_FAILED,
}

enum class AssistantTransfer {
    EXPORT_EMPTY,
    EXPORTED,
    IMPORTED,
    IMPORT_PARTIAL,
    IMPORT_FAILED,
    EXPORT_FAILED,
}

data class AssistantsUiState(
    val assistants: List<AssistantEntity> = emptyList(),
    val error: AssistantError? = null,
    val transfer: AssistantTransfer? = null,
    val imported: Int = 0,
    val skipped: Int = 0,
)

@HiltViewModel
class AssistantsViewModel @Inject constructor(
    private val repo: AssistantRepository,
) : ViewModel() {

    private val json = Json { ignoreUnknownKeys = true }
    private val _state = MutableStateFlow(AssistantsUiState())
    val state: StateFlow<AssistantsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                repo.observeAll().collect { assistants ->
                    _state.update { it.copy(assistants = assistants) }
                }
            } catch (_: Exception) {
                _state.update { it.copy(error = AssistantError.LOAD_FAILED) }
            }
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            try {
                repo.delete(id)
            } catch (_: Exception) {
                _state.update { it.copy(error = AssistantError.SAVE_FAILED) }
            }
        }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    /** 返回导出 JSON；没有助手时返回 null 并标记 EXPORT_EMPTY。 */
    fun exportJson(): String? {
        val assistants = _state.value.assistants
        if (assistants.isEmpty()) {
            _state.update { it.copy(transfer = AssistantTransfer.EXPORT_EMPTY) }
            return null
        }
        return runCatching { AssistantBackupCodec.encode(assistants) }
            .onFailure { _state.update { state -> state.copy(transfer = AssistantTransfer.EXPORT_FAILED) } }
            .getOrNull()
    }

    fun onExported() = _state.update { it.copy(transfer = AssistantTransfer.EXPORTED) }

    fun onExportFailed() = _state.update { it.copy(transfer = AssistantTransfer.EXPORT_FAILED) }

    fun onImportFailed() = _state.update {
        it.copy(transfer = AssistantTransfer.IMPORT_FAILED, imported = 0, skipped = 0)
    }

    fun importJson(text: String) {
        viewModelScope.launch {
            try {
                val decoded = AssistantBackupCodec.decode(text)
                var imported = 0
                var skipped = decoded.skipped
                for (entry in decoded.entries) {
                    try {
                        repo.save(
                            name = entry.name,
                            systemPrompt = entry.systemPrompt,
                            defaultModelRef = entry.defaultModelRef,
                            thinkingLevel = entry.thinkingLevel,
                            toolSetJson = json.encodeToString(entry.toolSet),
                            contextLimit = entry.contextLimit,
                            presetId = null,
                        )
                        imported++
                    } catch (_: Exception) {
                        skipped++
                    }
                }
                _state.update {
                    it.copy(
                        transfer = if (skipped > 0) {
                            AssistantTransfer.IMPORT_PARTIAL
                        } else {
                            AssistantTransfer.IMPORTED
                        },
                        imported = imported,
                        skipped = skipped,
                    )
                }
            } catch (_: Exception) {
                _state.update {
                    it.copy(
                        transfer = AssistantTransfer.IMPORT_FAILED,
                        imported = 0,
                        skipped = 0,
                    )
                }
            }
        }
    }

    fun clearTransfer() = _state.update {
        it.copy(transfer = null, imported = 0, skipped = 0)
    }
}
