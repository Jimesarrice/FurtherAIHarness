package dev.aiharness.feature.assistants

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.context.TokenMeter
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.repo.AssistantRepository
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.engine.ThinkingLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject

val ASSISTANT_TOOLS: List<String> = listOf(
    "calculate", "datetime", "read_url", "web_search", "deepseek_search",
    "doc_read", "doc_write", "doc_edit", "library_search", "meeting_read",
    "file_read", "file_write", "file_list", "file_search", "view_image",
)

private const val DEFAULT_PROMPT =
    "你是{{assistant_name}}，一个乐于助人的通用 AI 助手。今天是 {{date}}。请准确、简洁、有条理地回答问题；不确定时如实说明。"

data class AssistantEditorUiState(
    val id: String? = null,
    val name: String = "",
    val systemPrompt: String = DEFAULT_PROMPT,
    val defaultModelRef: String? = null,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.MEDIUM,
    val toolSet: Set<String> = emptySet(),
    val contextLimit: String = "4096",
    val models: List<ModelEntity> = emptyList(),
    val estimatedTokens: Int = 0,
    val saving: Boolean = false,
    val error: AssistantError? = null,
)

@HiltViewModel
class AssistantEditorViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repo: AssistantRepository,
    private val providers: ProviderRepository,
) : ViewModel() {

    private val editingId: String? = savedStateHandle.get<String>("assistantId")
        ?.takeUnless { it.isBlank() || it == "new" }

    private val json = Json { ignoreUnknownKeys = true }
    private val meter = TokenMeter()

    private val _state = MutableStateFlow(AssistantEditorUiState())
    val state: StateFlow<AssistantEditorUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                val models = providers.observeEnabledModels().first()
                val entity = editingId?.let { repo.byId(it) }
                _state.update { current ->
                    if (entity == null) {
                        current.copy(models = models, estimatedTokens = meter.estimate(DEFAULT_PROMPT))
                    } else {
                        current.copy(
                            id = entity.id,
                            name = entity.name,
                            systemPrompt = entity.systemPrompt,
                            defaultModelRef = entity.defaultModelRef,
                            thinkingLevel = ThinkingLevel.fromWire(entity.thinkingLevel),
                            toolSet = parseTools(entity.toolSetJson),
                            contextLimit = entity.contextLimit.toString(),
                            models = models,
                            estimatedTokens = meter.estimate(entity.systemPrompt),
                        )
                    }
                }
            } catch (_: Exception) {
                _state.update { it.copy(error = AssistantError.LOAD_FAILED) }
            }
        }
    }

    fun updateName(value: String) = _state.update { it.copy(name = value, error = null) }

    fun updatePrompt(value: String) = _state.update {
        it.copy(systemPrompt = value, estimatedTokens = meter.estimate(value), error = null)
    }

    fun setThinkingLevel(level: ThinkingLevel) = _state.update { it.copy(thinkingLevel = level) }

    fun setDefaultModel(modelEntityId: String?) = _state.update { it.copy(defaultModelRef = modelEntityId) }

    fun toggleTool(name: String) = _state.update { current ->
        val tools = if (name in current.toolSet) current.toolSet - name else current.toolSet + name
        current.copy(toolSet = tools)
    }

    fun updateContextLimit(value: String) = _state.update { it.copy(contextLimit = value, error = null) }

    fun save(onSaved: () -> Unit) {
        val current = _state.value
        if (current.saving) return
        if (current.name.isBlank()) {
            _state.update { it.copy(error = AssistantError.NAME_REQUIRED) }
            return
        }
        if (current.systemPrompt.isBlank()) {
            _state.update { it.copy(error = AssistantError.PROMPT_REQUIRED) }
            return
        }
        val limit = current.contextLimit.toIntOrNull()
        if (limit == null || limit < 1024 || limit > 1_048_576) {
            _state.update { it.copy(error = AssistantError.CONTEXT_INVALID) }
            return
        }
        _state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            try {
                repo.save(
                    id = current.id,
                    name = current.name,
                    systemPrompt = current.systemPrompt,
                    defaultModelRef = current.defaultModelRef,
                    thinkingLevel = current.thinkingLevel.wireKey,
                    toolSetJson = json.encodeToString(current.toolSet.sorted()),
                    contextLimit = limit,
                )
                _state.update { it.copy(saving = false) }
                onSaved()
            } catch (_: Exception) {
                _state.update { it.copy(saving = false, error = AssistantError.SAVE_FAILED) }
            }
        }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    private fun parseTools(raw: String): Set<String> =
        runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList()).toSet()
}
