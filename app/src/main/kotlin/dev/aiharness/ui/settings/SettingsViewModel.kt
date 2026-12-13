package dev.aiharness.ui.settings

import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.agent.DeepSeekChatTools
import dev.aiharness.agent.McpConfigCodec
import dev.aiharness.agent.McpServerConfig
import dev.aiharness.agent.SearchBudget
import dev.aiharness.agent.TaskListTool
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.feature.chat.ChatToolRegistryFactory
import dev.aiharness.feature.chat.McpSettingsDiscovery
import dev.aiharness.feature.chat.ToolModeSelection
import dev.aiharness.feature.chat.chatBuiltInToolCandidates
import dev.aiharness.core.data.db.AssistantEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.AssistantRepository
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.LocalContentPrivacy
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.data.settings.WebSearchMode
import dev.aiharness.core.data.settings.WebSearchProvider
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.core.engine.PromptMode
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.device.ContextProbeResult
import dev.aiharness.device.LocalContextProbe
import dev.aiharness.device.LocalModelInfo
import dev.aiharness.device.LocalModelStore
import dev.aiharness.engine.cloud.DeepSeekSupport
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ContextProbeUiState(
    val running: Boolean = false,
    val message: String = "",
    val result: ContextProbeResult? = null,
)

internal enum class LocalContentPrivacySaveState {
    IDLE, SAVING, FAILED,
}

/**
 * 设置页状态。
 *
 * 单一 StateFlow<AppSettings> 快照，UI 只读它、只调 setter —— 不做本地乐观更新，
 * 避免「界面显示已改、磁盘还没落」的不一致（DataStore 写入是毫秒级，没必要抢）。
 *
 * WhileSubscribed(5s)：旋转屏幕/短暂切后台不重新读盘，真正离开页面才停收集。
 */
@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val store: SettingsStore,
    private val providers: ProviderRepository,
    assistantRepository: AssistantRepository,
    private val localModelStore: LocalModelStore,
    private val contextProbe: LocalContextProbe,
    private val vault: SecretVault,
    val hostTools: dev.aiharness.device.AndroidHostTools,
    val speechAssets:dev.aiharness.device.SpeechAssets,
    speech: dev.aiharness.device.AppSpeechSynthesisService,
    private val chatToolRegistry: ChatToolRegistryFactory,
    private val deepSeekChatTools: DeepSeekChatTools,
    private val mcpDiscovery: McpSettingsDiscovery,
) : ViewModel() {

    internal val speechRoute = speech.observeStatus().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val localModels: StateFlow<List<LocalModelInfo>> = localModelStore.models

    /** null while DataStore is still loading, so the agreement never flashes for users who accepted it. */
    val agreementVersion: StateFlow<Int?> = store.acceptedAgreementVersion
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun acceptAgreement() {
        viewModelScope.launch { store.acceptAgreement(dev.aiharness.ui.USAGE_AGREEMENT_VERSION) }
    }

    val providerOptions: StateFlow<List<ProviderEntity>> = providers.observeProviders().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
    )

    internal var probeModelName by mutableStateOf<String?>(null)

    private val _probe = MutableStateFlow(ContextProbeUiState())
    val probe: StateFlow<ContextProbeUiState> = _probe.asStateFlow()

    internal suspend fun loadToolModeDefinitions(): List<ToolDefinition> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        chatBuiltInToolCandidates(chatToolRegistry.create(SearchBudget()).all(), deepSeekChatTools.definitions()) +
            TaskListTool.definition
    }

    fun probeContext(modelName: String) {
        if (_probe.value.running) return
        viewModelScope.launch {
            _probe.value = ContextProbeUiState(running = true, message = "准备探测…")
            val result = runCatching {
                contextProbe.probe(modelName) { message ->
                    _probe.update { it.copy(message = message) }
                }
            }.getOrElse {
                ContextProbeResult(modelName, null, emptyList(), "探测失败：${it.message}")
            }
            _probe.value = ContextProbeUiState(running = false, result = result)
        }
    }

    fun applyProbedContext() {
        val stable = _probe.value.result?.stableContext ?: return
        viewModelScope.launch {
            store.setLocalContextLimit(stable)
            _probe.value = ContextProbeUiState()
        }
    }

    fun dismissProbe() {
        _probe.value = ContextProbeUiState()
    }

    val settings: StateFlow<AppSettings> = store.settings.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AppSettings.DEFAULT,
    )

    val assistants: StateFlow<List<AssistantEntity>> = assistantRepository.observeAll().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
    )

    /** 动态取色需要 Android 12（API 31）；低版本置灰并给出原因，而不是隐藏。 */
    val dynamicColorSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /** 只有存在有效 DeepSeek Key 时才展示工具开关（避免无 Key 用户看到无效选项）。 */
    val deepSeekConfigured: StateFlow<Boolean> = providers.observeProviders()
        .map { list ->
            list.any { provider ->
                DeepSeekSupport.isDeepSeek(provider.baseUrl) &&
                    !providers.apiKeyFor(provider).isNullOrBlank()
            }
        }
        .flowOn(Dispatchers.IO)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { store.setThemeMode(mode.storageKey) }
    }

    fun setDynamicColor(enabled: Boolean) {
        viewModelScope.launch { store.setDynamicColor(enabled) }
    }

    fun setLiquidGlassEnabled(enabled: Boolean) {
        viewModelScope.launch { store.setLiquidGlassEnabled(enabled) }
    }

    fun setRunGlowEnabled(enabled: Boolean) {
        viewModelScope.launch { store.setRunGlowEnabled(enabled) }
    }

    fun setRunGlowIntensity(intensity: String) {
        viewModelScope.launch { store.setRunGlowIntensity(intensity) }
    }

    fun setHomeTouchGlowEnabled(enabled: Boolean) {
        viewModelScope.launch { store.setHomeTouchGlowEnabled(enabled) }
    }

    fun setChatPetEnabled(enabled: Boolean) {
        viewModelScope.launch { store.setChatPetEnabled(enabled) }
    }

    fun setLanguage(language: dev.aiharness.core.data.settings.Language) {
        viewModelScope.launch { store.setLanguage(language.storageKey) }
    }

    fun setContextLimit(value: Int) {
        viewModelScope.launch { store.setContextLimit(value) }
    }

    fun setThinkingLevel(level: ThinkingLevel) {
        viewModelScope.launch { store.setDefaultThinkingLevel(level.wireKey) }
    }

    fun setDeepSeekToolsEnabled(enabled: Boolean) {
        viewModelScope.launch { store.setDeepSeekToolsEnabled(enabled) }
    }

    fun setDeepSeekToolsForOtherModels(enabled: Boolean) {
        viewModelScope.launch { store.setDeepSeekToolsForOtherModels(enabled) }
    }

    fun setDefaultAssistant(id: String?) {
        viewModelScope.launch { store.setDefaultAssistant(id) }
    }

    fun setPromptMode(mode: PromptMode) {
        viewModelScope.launch { store.setPromptMode(mode.storageKey) }
    }

    fun setDeepSeekContextLimit(value: Int) {
        viewModelScope.launch { store.setDeepSeekContextLimit(value) }
    }

    fun setOnlineContextLimit(value: Int) {
        viewModelScope.launch { store.setOnlineContextLimit(value) }
    }

    fun setLocalContextLimit(value: Int) {
        viewModelScope.launch { store.setLocalContextLimit(value) }
    }

    fun setOnlineThinkingLevel(level: ThinkingLevel) {
        viewModelScope.launch { store.setOnlineThinkingLevel(level.wireKey) }
    }

    fun setGeekSystemPrompt(value: String) {
        viewModelScope.launch { store.setGeekSystemPrompt(value) }
    }

    fun setGeekSkills(ids: Set<String>) {
        viewModelScope.launch { store.setGeekSkills(ToolModeSelection.encode(ids)) }
    }

    fun setModeTools(mode: PromptMode, names: Set<String>?) {
        viewModelScope.launch { store.setModeTools(mode, ToolModeSelection.encode(names)) }
    }

    fun setCustomSkillsJson(value: String) {
        viewModelScope.launch { store.setCustomSkillsJson(value) }
    }

    internal suspend fun refreshMcpTools(
        server: McpServerConfig,
        confirm: suspend (String, String) -> Boolean,
    ) = mcpDiscovery.refresh(server, confirm)

    internal suspend fun saveMcpServer(original: McpServerConfig?, server: McpServerConfig): Boolean =
        changeMcpServers { raw ->
            McpConfigCodec.edit(raw, server.id, matchesCurrent = { it == original }) { server }
        }

    internal suspend fun removeMcpServer(server: McpServerConfig): Boolean = changeMcpServers { raw ->
        McpConfigCodec.edit(raw, server.id, matchesCurrent = { it == server }) { null }
    }

    internal suspend fun setMcpServerEnabled(server: McpServerConfig, enabled: Boolean): Boolean =
        changeMcpServers { raw ->
            McpConfigCodec.edit(raw, server.id, matchesCurrent = { it?.discoveryKey == server.discoveryKey }) {
                it?.copy(enabled = enabled)
            }
        }

    internal suspend fun setMcpToolDisabled(server: McpServerConfig, name: String, disabled: Boolean): Boolean =
        changeMcpServers { raw ->
            McpConfigCodec.edit(raw, server.id, matchesCurrent = { it?.discoveryKey == server.discoveryKey }) { current ->
                current?.copy(disabledTools = if (disabled) current.disabledTools + name else current.disabledTools - name)
            }
        }

    internal suspend fun removeLegacyMcpToolDisable(name: String): Boolean = try {
        store.updateMcpDisabledTools { ToolModeSelection.encode(ToolModeSelection.decode(it).orEmpty() - name) }
        true
    } catch (_: java.io.IOException) {
        false
    }

    private suspend fun changeMcpServers(change: (String) -> String?): Boolean = try {
        store.updateMcpServersJson(change)
    } catch (_: java.io.IOException) {
        false
    }

    fun setWebSearchMode(mode: WebSearchMode) {
        viewModelScope.launch { store.setWebSearchMode(mode.storageKey) }
    }

    fun setWebSearchProvider(provider: WebSearchProvider) {
        viewModelScope.launch { store.setWebSearchProvider(provider.storageKey) }
    }

    fun setWebSearchEndpoint(value: String) {
        viewModelScope.launch { store.setWebSearchEndpoint(value.trim()) }
    }

    /** 非 DeepSeek 搜索 Key：明文只进 Keystore，DataStore 只保存引用。 */
    fun saveWebSearchApiKey(value: String) {
        viewModelScope.launch {
            val current = store.settings.first()
            if (value.isBlank()) {
                current.webSearchKeyRef.takeIf { it.isNotBlank() }?.let { vault.delete(it) }
                store.setWebSearchKeyRef("")
                return@launch
            }
            val ref = current.webSearchKeyRef.takeIf { it.isNotBlank() } ?: vault.newKeyRef()
            vault.put(ref, value.trim())
            store.setWebSearchKeyRef(ref)
        }
    }

    val cloudDictationEnabled = store.cloudDictationEnabled.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), false,
    )

    fun setDictationStreamingOnly(enabled: Boolean) {
        viewModelScope.launch { store.setDictationStreamingOnly(enabled) }
    }

    fun setDictationAutoSend(enabled: Boolean) {
        viewModelScope.launch { store.setDictationAutoSend(enabled) }
    }

    fun setDefaultDictationRoute(route: dev.aiharness.core.data.settings.DictationRoutePreference) {
        viewModelScope.launch { realtimeEdit { store.setDefaultDictationRoute(route) } }
    }

    private val _realtimeSettingsError = kotlinx.coroutines.flow.MutableStateFlow(false)
    val realtimeSettingsError = _realtimeSettingsError.asStateFlow()

    private suspend fun realtimeEdit(edit: suspend () -> Unit) {
        _realtimeSettingsError.value = try {
            edit()
            false
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            true
        }
    }

    fun setRealtimeBilling(accepted: Boolean) = viewModelScope.launch {
        realtimeEdit { store.setRealtimeBillingAccepted(accepted) }
    }

    fun setRealtimeWorkspace(value: String) = viewModelScope.launch {
        realtimeEdit {
            val label = value.trim()
            require(dev.aiharness.device.RealtimeDictationRecipient.fromWorkspaceLabel(label) != null)
            store.setRealtimeWorkspace(label)
        }
    }

    fun setRealtimeKey(value: String?) = viewModelScope.launch {
        realtimeEdit {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                val ref = value?.trim()?.let { bearer ->
                    require(bearer.length in 1..512 && Regex("[A-Za-z0-9._~+/-]+=*").matches(bearer))
                    vault.newKeyRef().also { vault.put(it, bearer) }
                }
                val previous = try {
                    store.replaceRealtimeKeyRef(ref)
                } catch (e: Exception) {
                    ref?.let { vault.delete(it) }
                    throw e
                }
                previous?.let { vault.delete(it) }
            }
        }
    }

    fun resetRealtimeUsage() = viewModelScope.launch {
        realtimeEdit { store.resetRealtimeUsage() }
    }

    val privacyInterpretation = store.interpretSettings

    fun setInterpretationRoute(route: dev.aiharness.core.data.settings.InterpretRoutePreference) {
        viewModelScope.launch { store.setInterpretRoute(route) }
    }

    fun setMeetingCloudAudioEnabled(enabled: Boolean) {
        viewModelScope.launch { store.setMeetingCloudAudioEnabled(enabled) }
    }

    private val _localContentPrivacySaveState = MutableStateFlow(LocalContentPrivacySaveState.IDLE)
    internal val localContentPrivacySaveState = _localContentPrivacySaveState.asStateFlow()

    fun setLocalContentPrivacy(mode: LocalContentPrivacy) {
        viewModelScope.launch {
            val state = _localContentPrivacySaveState.value
            if (state == LocalContentPrivacySaveState.SAVING ||
                !_localContentPrivacySaveState.compareAndSet(state, LocalContentPrivacySaveState.SAVING)
            ) return@launch

            var result = LocalContentPrivacySaveState.IDLE
            try {
                // Even the current effective mode may not have been explicitly selected yet.
                store.setLocalContentPrivacy(mode)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                result = LocalContentPrivacySaveState.FAILED
            } finally {
                _localContentPrivacySaveState.value = result
            }
        }
    }

    fun setCloudDictationEnabled(enabled: Boolean) {
        viewModelScope.launch { store.setCloudDictationEnabled(enabled) }
    }

    fun setAudioProviderId(id: String?) {
        viewModelScope.launch { store.setAudioProviderId(id.orEmpty()) }
    }

    fun setAsrModel(value: String) {
        viewModelScope.launch { store.setAsrModel(value) }
    }

    fun setTtsModel(value: String) {
        viewModelScope.launch { store.setTtsModel(value) }
    }

    fun deleteTtsModels(customVoice:Boolean=false){viewModelScope.launch{runCatching{speechAssets.deleteTts(customVoice)}.onFailure{speechAssets.progress.value=it.message?:"删除失败"}}}

    fun setTtsBackend(value:String){viewModelScope.launch{store.setTtsBackend(value)}}
    fun setQwenTtsVoice(value:String){viewModelScope.launch{store.setQwenTtsVoice(value)}}

    fun setTtsVoice(value: String) {
        viewModelScope.launch { store.setTtsVoice(value) }
    }
}