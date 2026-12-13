package dev.aiharness.feature.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.engine.cloud.DiscoveredModel
import dev.aiharness.engine.cloud.OpenAiUrlPolicy
import dev.aiharness.engine.cloud.ProviderPresets
import dev.aiharness.engine.cloud.DiscoveryResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ProvidersViewModel @Inject constructor(
    private val store: ProvidersStore,
    private val discoverer: ModelDiscoverer,
    private val deepSeekSync: DeepSeekSyncService,
) : ViewModel() {

    val preferences get() = store.preferences

    fun setDefaultProvider(id: String) = savePreference { store.setDefault(id) }

    fun reorder(ids: List<String>) = savePreference { store.reorderProviders(ids) }

    private fun savePreference(action: suspend () -> Unit) {
        viewModelScope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { _banner.value = ProviderFormError.SAVE_FAILED }
        }
    }

    private val _rows = MutableStateFlow<List<ProviderRow>>(emptyList())
    val rows: StateFlow<List<ProviderRow>> = _rows.asStateFlow()

    private val _editor = MutableStateFlow<ProviderEditorState?>(null)
    val editor: StateFlow<ProviderEditorState?> = _editor.asStateFlow()

    private val _banner = MutableStateFlow<ProviderFormError?>(null)
    val banner: StateFlow<ProviderFormError?> = _banner.asStateFlow()

    private val _balances = MutableStateFlow<Map<String, DeepSeekBalanceUi>>(emptyMap())

    init {
        viewModelScope.launch {
            combine(store.observeProviders(), modelCounts(), _balances) { providers, counts, balances ->
                providers.map { ProviderRow(it, counts[it.id] ?: 0, balances[it.id]) }
            }.collect { _rows.value = it }
        }
        viewModelScope.launch { refreshDeepSeekInternal() }
    }

    /** 每次进入供应商页：对 DeepSeek 官方供应商自动同步模型并刷新余额。 */
    fun refreshDeepSeek() {
        viewModelScope.launch { refreshDeepSeekInternal() }
    }

    private suspend fun refreshDeepSeekInternal() {
        val providers = store.observeProviders().first()
        for (provider in providers) {
            if (!deepSeekSync.isDeepSeek(provider)) continue
            if (store.apiKeyFor(provider).isNullOrBlank()) continue
            runCatching { deepSeekSync.sync(provider) }
            runCatching { deepSeekSync.balance(provider) }
                .onSuccess { balance ->
                    _balances.update { it + (provider.id to balance.toUi()) }
                }
        }
    }

    /** 每个供应商的模型数；ModelDao 没有全量查询，按 provider 组合观察。 */
    private fun modelCounts(): Flow<Map<String, Int>> =
        store.observeProviders().flatMapLatest { providers ->
            if (providers.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(providers.map { p ->
                    store.observeModels(p.id).map { models -> p.id to models.size }
                }) { pairs -> pairs.toMap() }
            }
        }

    private var discoveryJob: Job? = null
    private var discoveryGeneration = 0L

    private fun cancelDiscovery() {
        discoveryGeneration++
        discoveryJob?.cancel()
        discoveryJob = null
        _editor.update { it?.copy(discovering = false) }
    }

    fun startAdd() {
        if (_editor.value?.saving == true) return
        cancelDiscovery()
        _editor.value = ProviderEditorState(choosingPreset = true)
    }

    /** Switching vendor deliberately clears the previous key and model selection. */
    fun selectPreset(id: String?) {
        if (_editor.value?.isEditing == true || _editor.value?.saving == true) return
        val preset = ProviderPresets.byId(id)
        if (id != null && preset == null) return
        cancelDiscovery()
        _editor.value = if (preset == null) ProviderEditorState() else ProviderEditorState(
            presetId = preset.id,
            advanced = false,
            name = preset.displayName,
            apiType = preset.apiType,
            baseUrl = preset.baseUrl,
            discovery = DiscoveryResult(models = preset.modelIds.map { DiscoveredModel(it) }, fromCatalog = true),
            selected = setOf(preset.modelIds.first()),
        )
    }

    fun choosePreset() {
        if (_editor.value?.isEditing == true || _editor.value?.saving == true) return
        cancelDiscovery()
        _editor.value = ProviderEditorState(choosingPreset = true)
    }

    fun toggleAdvanced() = _editor.update { it?.copy(advanced = !it.advanced) }

    fun toggleGeneration() = _editor.update { it?.copy(generationExpanded = !it.generationExpanded) }

    fun updateGeneration(field: GenerationField, value: String) = _editor.update { current ->
        current?.copy(generation = current.generation + (field to value), error = null)
    }

    fun startEdit(row: ProviderRow) {
        if (_editor.value?.saving == true) return
        cancelDiscovery()
        val generation = discoveryGeneration
        viewModelScope.launch {
            try {
                val provider = store.providerById(row.provider.id) ?: return@launch
                val models = store.observeModels(provider.id).first()
                if (generation != discoveryGeneration) return@launch
                _editor.value = ProviderEditorState(
                    id = provider.id,
                    name = provider.name,
                    apiType = provider.apiType,
                    baseUrl = provider.baseUrl,
                    savedBaseUrl = provider.baseUrl,
                    savedApiType = provider.apiType,
                    existingKey = provider.keyRef != null,
                    generation = provider.generationOptions.toDraft(),
                    existingModelIds = models.map { it.modelId }.toSet(),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (generation == discoveryGeneration) _banner.value = ProviderFormError.LOAD_FAILED
            }
        }
    }

    fun dismissEditor() {
        if (_editor.value?.saving == true) return
        cancelDiscovery()
        _editor.value = null
    }

    fun updateName(value: String) = _editor.update { it?.copy(name = value, error = null) }

    fun updateApiType(value: String) {
        if (value !in API_TYPES || value == _editor.value?.apiType) return
        cancelDiscovery()
        _editor.update { current ->
            current?.let {
                val canSuggest = !it.isEditing && it.presetId == null &&
                    (it.baseUrl.isBlank() || it.suggestedAddressApplied)
                val updated = it.copy(
                    apiType = value,
                    baseUrl = if (canSuggest) suggestedBaseUrl(value) else it.baseUrl,
                    suggestedAddressApplied = canSuggest,
                    discovery = if (it.presetId == null) null else it.discovery,
                    selected = if (it.presetId == null) emptySet() else it.selected,
                    error = null,
                )
                if (ProviderRepository.sameBaseUrl(it.requestBaseUrl, updated.requestBaseUrl)) updated
                else updated.copy(apiKey = "")
            }
        }
    }

    fun updateBaseUrl(value: String) {
        cancelDiscovery()
        _editor.update { current ->
            current?.let {
                val edited = it.copy(baseUrl = value, suggestedAddressApplied = false)
                val addressChanged = !ProviderRepository.sameBaseUrl(it.requestBaseUrl, edited.requestBaseUrl)
                if (addressChanged) edited.copy(
                    apiKey = "", presetId = null, discovery = null, selected = emptySet(), error = null,
                ) else edited.copy(error = null)
            }
        }
    }

    fun updateApiKey(value: String) {
        cancelDiscovery()
        _editor.update { it?.copy(apiKey = value, error = null) }
    }

    fun updateManualInput(value: String) = _editor.update { it?.copy(manualInput = value) }

    fun toggleModel(modelId: String) = _editor.update { current ->
        current?.let {
            val selected = if (modelId in it.selected) it.selected - modelId else it.selected + modelId
            it.copy(selected = selected)
        }
    }

    fun setAllDiscoveredModelsSelected(selected: Boolean) = _editor.update { current ->
        if (current == null || current.presetId != null || current.discovering || current.saving) return@update current
        val models = current.discovery?.models.orEmpty()
        if (models.isEmpty()) return@update current
        current.copy(selected = if (selected) models.map { it.id }.toSet() else emptySet())
    }

    fun discover() {
        val current = _editor.value ?: return
        if (!isValidBaseUrl(current.requestBaseUrl, current.apiType)) {
            _editor.value = current.copy(error = ProviderFormError.BASE_URL_INVALID)
            return
        }
        if (current.saving) return
        if (current.presetId != null && current.apiKey.isBlank() && !current.existingKey) {
            _editor.value = current.copy(error = ProviderFormError.API_KEY_REQUIRED)
            return
        }
        cancelDiscovery()
        val generation = discoveryGeneration
        discoveryJob = viewModelScope.launch {
            _editor.update { it?.copy(discovering = true, error = null) }
            try {
                val key = resolveKey(current)
                val result = discoverer.discover(current.requestBaseUrl, current.apiType, key)
                if (generation != discoveryGeneration) return@launch
                if (result.models.isEmpty() && current.presetId != null) {
                    _editor.update { it?.copy(discovering = false, error = ProviderFormError.DISCOVERY_FAILED) }
                    return@launch
                }
                _editor.update { it?.copy(
                    discovering = false,
                    discovery = result,
                    selected = if (current.presetId == null) result.models.map { m -> m.id }.toSet()
                        else current.selected.intersect(result.models.map { m -> m.id }.toSet())
                            .ifEmpty { result.models.take(1).map { m -> m.id }.toSet() },
                    error = if (result.models.isEmpty() && !result.manualFallback) {
                        ProviderFormError.DISCOVERY_FAILED
                    } else null,
                ) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (generation == discoveryGeneration) _editor.update { it?.copy(discovering = false, error = ProviderFormError.DISCOVERY_FAILED) }
            }
        }
    }

    fun save() {
        val current = _editor.value ?: return
        if (current.saving || current.discovering) return
        if (current.presetId != null && current.apiKey.isBlank() && !current.existingKey) {
            _editor.value = current.copy(error = ProviderFormError.API_KEY_REQUIRED)
            return
        }
        if (current.presetId != null && current.selected.isEmpty() && parseManualIds(current.manualInput).isEmpty()) {
            _editor.value = current.copy(error = ProviderFormError.MODEL_REQUIRED)
            return
        }
        if (current.name.isBlank()) {
            _editor.value = current.copy(error = ProviderFormError.NAME_REQUIRED)
            return
        }
        if (!isValidBaseUrl(current.requestBaseUrl, current.apiType)) {
            _editor.value = current.copy(error = ProviderFormError.BASE_URL_INVALID)
            return
        }
        val generation = current.generation.parseGeneration(current.apiType, current.requestBaseUrl)
        if (generation == null) {
            _editor.value = current.copy(generationExpanded = true, error = ProviderFormError.INVALID_GENERATION)
            return
        }
        val providerId = current.id ?: current.pendingProviderId ?: UUID.randomUUID().toString()
        _editor.value = current.copy(saving = true, error = null, pendingProviderId = providerId)
        viewModelScope.launch {
            try {
                val provider = store.saveProvider(
                    id = providerId,
                    name = current.name,
                    apiType = current.apiType,
                    baseUrl = current.requestBaseUrl,
                    apiKey = current.apiKey.trim().ifBlank { null },
                    updateGeneration = { previous -> previous.withEditedFields(current.apiType, generation) },
                )
                val discovered = current.discovery?.models.orEmpty()
                val selectedDiscovered = discovered.filter { it.id in current.selected }
                val manualIds = parseManualIds(current.manualInput)
                    .filter { id -> id !in current.existingModelIds && selectedDiscovered.none { it.id == id } }
                    .map { DiscoveredModel(it) }
                val toAdd = (selectedDiscovered + manualIds)
                    .distinctBy { it.id }
                    .filter { it.id !in current.existingModelIds }
                if (toAdd.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    store.insertModels(toAdd.map { model ->
                        model.toModelEntity(
                            providerId = provider.id,
                            capabilities = discoverer.capabilitiesFor(model),
                            now = now,
                            entityId = UUID.randomUUID().toString(),
                        )
                    })
                }
                _editor.value = null
                if (deepSeekSync.isDeepSeek(provider)) {
                    refreshDeepSeek()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _editor.update { it?.copy(saving = false, error = ProviderFormError.SAVE_FAILED) }
            }
        }
    }

    fun delete(row: ProviderRow) {
        viewModelScope.launch {
            try {
                store.deleteProvider(row.provider)
            } catch (_: Exception) {
                _banner.value = ProviderFormError.SAVE_FAILED
            }
        }
    }

    fun clearBanner() {
        _banner.value = null
    }

    private suspend fun resolveKey(editor: ProviderEditorState): String? {
        if (editor.apiKey.isNotBlank()) return editor.apiKey.trim()
        val id = editor.id ?: return null
        val provider = store.providerById(id) ?: return null
        if (!ProviderRepository.sameBaseUrl(provider.baseUrl, editor.requestBaseUrl)) return null
        return store.apiKeyFor(provider)
    }

    private fun parseManualIds(raw: String): List<String> =
        raw.split(',', '\n', ' ', '\t')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun isValidBaseUrl(url: String, apiType: String): Boolean {
        if (apiType != ProviderRepository.API_ANTHROPIC) {
            return OpenAiUrlPolicy.isAllowed(url)
        }
        return runCatching {
            val uri = java.net.URI(url.trim())
            uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
                uri.port in -1..65535 && uri.port != 0 &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null
        }.getOrDefault(false)
    }

    companion object {
        val API_TYPES = ProviderRepository.API_TYPES
    }
}
