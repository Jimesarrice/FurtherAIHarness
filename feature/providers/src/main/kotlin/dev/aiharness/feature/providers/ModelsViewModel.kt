package dev.aiharness.feature.providers

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.engine.CapabilitySource
import dev.aiharness.core.engine.ModelCapabilities
import dev.aiharness.core.engine.ModelCapabilitiesJson
import dev.aiharness.core.engine.ThinkingForm
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.ThinkingSpec
import dev.aiharness.engine.cloud.DiscoveredModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class ModelsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val store: ProvidersStore,
    private val discoverer: ModelDiscoverer,
    private val deepSeekSync: DeepSeekSyncService,
) : ViewModel() {

    val preferences get() = store.preferences

    fun setDefaultModel(model: ModelEntity) {
        if (model.enabled && model.providerId == providerId) savePreference { store.setDefault(providerId, model.id) }
    }

    fun reorder(ids: List<String>) = savePreference { store.reorderModels(providerId, ids) }

    private fun savePreference(action: suspend () -> Unit) {
        viewModelScope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { _state.update { it.copy(banner = ProviderFormError.SAVE_FAILED) } }
        }
    }

    val providerId: String = savedStateHandle.get<String>("providerId").orEmpty()

    private val _state = MutableStateFlow(ModelsUiState())
    val state: StateFlow<ModelsUiState> = _state.asStateFlow()

    init {
        if (providerId.isNotBlank()) {
            viewModelScope.launch { store.observeModels(providerId).collect { models ->
                _state.update { it.copy(models = models) }
            } }
            viewModelScope.launch {
                val provider = store.providerById(providerId)
                _state.update { it.copy(provider = provider) }
                provider?.let { refreshDeepSeekInternal(it) }
            }
        }
    }

    /** 手动刷新 DeepSeek 模型与余额（进入页面时也会自动执行一次）。 */
    fun refreshDeepSeek() {
        val provider = _state.value.provider ?: return
        viewModelScope.launch { refreshDeepSeekInternal(provider) }
    }

    private suspend fun refreshDeepSeekInternal(provider: dev.aiharness.core.data.db.ProviderEntity) {
        if (!deepSeekSync.isDeepSeek(provider)) return
        _state.update { it.copy(syncing = true, syncResult = null, syncError = null) }
        runCatching { deepSeekSync.sync(provider) }
            .onSuccess { outcome -> _state.update { it.copy(syncing = false, syncResult = outcome) } }
            .onFailure { t -> _state.update { it.copy(syncing = false, syncError = t.message ?: "同步失败") } }
        runCatching { deepSeekSync.balance(provider) }
            .onSuccess { balance -> _state.update { it.copy(balance = balance.toUi()) } }
    }

    private var discoveryJob: Job? = null

    fun openAdd() {
        if (_state.value.addOpen) return
        _state.update { it.copy(addOpen = true, discovery = DiscoveryUiState()) }
        discover()
    }

    fun closeAdd() {
        if (!_state.value.discovery.saving) resetAdd()
    }

    private fun resetAdd() {
        discoveryJob?.cancel()
        discoveryJob = null
        _state.update { it.copy(addOpen = false, discovery = DiscoveryUiState()) }
    }

    fun discover() {
        val current = _state.value
        val provider = current.provider ?: return
        if (!current.addOpen || current.discovery.discovering || current.discovery.saving) return
        _state.update { it.copy(discovery = it.discovery.copy(discovering = true, error = null)) }
        discoveryJob = viewModelScope.launch {
            try {
                val key = store.apiKeyFor(provider)
                val result = discoverer.discover(provider.baseUrl, provider.apiType, key)
                // A discovery adapter may swallow cancellation when falling back to a catalog.
                ensureActive()
                _state.update { it.copy(discovery = it.discovery.copy(
                    discovering = false,
                    result = result,
                    selected = result.models.map { m -> m.id }.toSet(),
                    error = it.discovery.error ?: ProviderFormError.DISCOVERY_FAILED.takeIf {
                        result.models.isEmpty() && !result.manualFallback
                    },
                )) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                _state.update { it.copy(discovery = it.discovery.copy(
                    discovering = false,
                    error = it.discovery.error ?: ProviderFormError.DISCOVERY_FAILED,
                )) }
            }
        }
    }

    fun toggleDiscovery(modelId: String) = _state.update { current ->
        val selected = if (modelId in current.discovery.selected) {
            current.discovery.selected - modelId
        } else {
            current.discovery.selected + modelId
        }
        current.copy(discovery = current.discovery.copy(selected = selected))
    }

    fun setAllDiscoveredModelsSelected(selected: Boolean) = _state.update { current ->
        val discovery = current.discovery
        if (!current.addOpen || discovery.discovering || discovery.saving) return@update current
        val models = discovery.result?.models.orEmpty()
        if (models.isEmpty()) return@update current
        val ids = if (selected) models.map { it.id }.toSet() else emptySet()
        current.copy(discovery = discovery.copy(selected = ids))
    }

    fun updateManualInput(value: String) = _state.update {
        it.copy(discovery = it.discovery.copy(manualInput = value))
    }

    fun addSelected() {
        val current = _state.value
        val provider = current.provider ?: return
        val discovery = current.discovery
        if (!current.addOpen || discovery.saving) return
        val existing = current.models.map { it.modelId }.toSet()
        val discovered = discovery.result?.models.orEmpty()
        val selected = discovered.filter { it.id in discovery.selected }
        val manual = parseManualIds(discovery.manualInput)
            .filter { it !in existing && it !in discovery.selected }
            .map { DiscoveredModel(it) }
        val toAdd = (selected + manual)
            .distinctBy { it.id }
            .filter { it.id !in existing }
        if (toAdd.isEmpty()) {
            closeAdd()
            return
        }
        _state.update { it.copy(discovery = it.discovery.copy(saving = true, error = null)) }
        viewModelScope.launch {
            try {
                val now = System.currentTimeMillis()
                store.insertModels(toAdd.map { model ->
                    model.toModelEntity(
                        providerId = provider.id,
                        capabilities = discoverer.capabilitiesFor(model),
                        now = now,
                        entityId = UUID.randomUUID().toString(),
                    )
                })
                resetAdd()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(discovery = it.discovery.copy(saving = false, error = ProviderFormError.SAVE_FAILED)) }
            }
        }
    }

    fun toggleEnabled(model: ModelEntity) {
        viewModelScope.launch {
            try {
                store.updateModel(model.copy(enabled = !model.enabled))
            } catch (_: Exception) {
                _state.update { it.copy(banner = ProviderFormError.SAVE_FAILED) }
            }
        }
    }

    fun deleteModel(model: ModelEntity) {
        viewModelScope.launch {
            try {
                store.deleteModel(model)
            } catch (_: Exception) {
                _state.update { it.copy(banner = ProviderFormError.SAVE_FAILED) }
            }
        }
    }

    fun editCapability(model: ModelEntity) {
        if (_state.value.capability?.saving == true) return
        val caps = ModelCapabilitiesJson.decode(model.capabilitiesJson)
        _state.update { it.copy(capability = CapabilityEditorState(
            modelId = model.id,
            modelRef = model.modelId,
            displayName = model.displayName,
            contextWindow = caps.contextWindow?.toString().orEmpty(),
            maxOutput = caps.maxOutput?.toString().orEmpty(),
            vision = caps.vision,
            audioIn = caps.audioIn,
            fileIn = caps.fileIn,
            tools = caps.tools,
            form = caps.thinking.form,
            levels = caps.thinking.levels.toSet(),
            defaultLevel = caps.thinking.defaultLevel,
        )) }
    }

    fun updateContextWindow(value: String) = _state.update {
        it.copy(capability = it.capability?.copy(contextWindow = value, error = null))
    }

    fun updateMaxOutput(value: String) = _state.update {
        it.copy(capability = it.capability?.copy(maxOutput = value, error = null))
    }

    fun setVision(value: Boolean) = _state.update {
        it.copy(capability = it.capability?.copy(vision = value))
    }

    fun setAudio(value: Boolean) = _state.update {
        it.copy(capability = it.capability?.copy(audioIn = value))
    }

    fun setFile(value: Boolean) = _state.update {
        it.copy(capability = it.capability?.copy(fileIn = value))
    }

    fun setTools(value: Boolean) = _state.update {
        it.copy(capability = it.capability?.copy(tools = value))
    }

    fun setThinkingForm(form: ThinkingForm) = _state.update {
        it.copy(capability = it.capability?.copy(form = form, error = null))
    }

    fun toggleLevel(level: ThinkingLevel) = _state.update { current ->
        val cap = current.capability ?: return@update current
        val levels = if (level in cap.levels) cap.levels - level else cap.levels + level
        current.copy(capability = cap.copy(levels = levels))
    }

    fun setDefaultLevel(level: ThinkingLevel) = _state.update {
        it.copy(capability = it.capability?.copy(defaultLevel = level))
    }

    fun cancelCapability() = _state.update {
        if (it.capability?.saving == true) it else it.copy(capability = null)
    }

    fun saveCapability() {
        val cap = _state.value.capability ?: return
        if (cap.saving) return
        val context = parseNullableLong(cap.contextWindow)
        val output = parseNullableLong(cap.maxOutput)
        if (context == INVALID || output == INVALID) {
            _state.update { it.copy(capability = cap.copy(error = ProviderFormError.INVALID_NUMBER)) }
            return
        }
        val model = _state.value.models.firstOrNull { it.id == cap.modelId } ?: return
        val capabilities = ModelCapabilities(
            contextWindow = context,
            maxOutput = output,
            vision = cap.vision,
            audioIn = cap.audioIn,
            fileIn = cap.fileIn,
            tools = cap.tools,
            thinking = ThinkingSpec(
                form = cap.form,
                levels = ThinkingLevel.entries.filter { it in cap.levels },
                defaultLevel = cap.defaultLevel,
            ),
            source = CapabilitySource.USER_MANUAL,
        )
        _state.update { it.copy(capability = cap.copy(saving = true, error = null)) }
        viewModelScope.launch {
            try {
                store.updateModel(model.copy(capabilitiesJson = ModelCapabilitiesJson.encode(capabilities)))
                _state.update { it.copy(capability = null) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(capability = cap.copy(error = ProviderFormError.SAVE_FAILED)) }
            }
        }
    }

    fun clearBanner() = _state.update { it.copy(banner = null) }

    private fun parseManualIds(raw: String): List<String> =
        raw.split(',', '\n', ' ', '\t').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private fun parseNullableLong(raw: String): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        return text.toLongOrNull()?.takeIf { it > 0 } ?: INVALID
    }

    private companion object {
        val INVALID = Long.MIN_VALUE
    }
}
