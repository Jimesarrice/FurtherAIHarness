package dev.aiharness.core.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "aiharness_settings")

/**
 * 设置读写（DataStore Preferences）。
 *
 * 读：单个 Flow<AppSettings> 快照，UI collectAsState 即可，不做手工刷新。
 * 写：每个字段一个 suspend setter，内部 edit 是原子的。
 *
 * 读失败时界面仍可用，但不得把缺失的隐私设置当作用户许可。
 */
class SettingsStore(private val dataStore: DataStore<Preferences>) {

    val sessionListPreferences: Flow<SessionListPreferences> = dataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { prefs ->
            SessionListPreferences(
                groupingEnabled = prefs[KEY_SESSION_GROUPING] ?: true,
                flatSort = FlatSessionSort.entries.firstOrNull { it.wireKey == prefs[KEY_SESSION_FLAT_SORT] }
                    ?: FlatSessionSort.RECENT,
                collapsedGroupIds = prefs[KEY_SESSION_COLLAPSED_GROUPS].orEmpty(),
            )
        }.distinctUntilChanged()

    suspend fun setSessionGroupingEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_SESSION_GROUPING] = enabled }
    }

    suspend fun setFlatSessionSort(sort: FlatSessionSort) {
        dataStore.edit { it[KEY_SESSION_FLAT_SORT] = sort.wireKey }
    }

    suspend fun setSessionGroupCollapsed(id: String, collapsed: Boolean) {
        dataStore.edit {
            val ids = it[KEY_SESSION_COLLAPSED_GROUPS].orEmpty()
            it[KEY_SESSION_COLLAPSED_GROUPS] = if (collapsed) ids + id else ids - id
        }
    }

    val providerPreferences: Flow<ProviderPreferences> = dataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { prefs ->
            ProviderPreferences(
                defaultProviderId = prefs[providerDefaultKey],
                defaultModelId = prefs[modelDefaultKey],
                providerOrder = prefs[providerOrderKey].orderedIds(),
                modelOrders = prefs.asMap().entries.mapNotNull { (key, value) ->
                    if (key.name.startsWith(modelOrderPrefix) && value is String)
                        key.name.removePrefix(modelOrderPrefix) to value.orderedIds() else null
                }.toMap(),
            )
        }.distinctUntilChanged()

    suspend fun setProviderDefault(providerId: String, modelId: String? = null) {
        dataStore.edit { prefs ->
            if (modelId != null) prefs[modelDefaultKey] = modelId
            else if (prefs[providerDefaultKey] != providerId) prefs.remove(modelDefaultKey)
            prefs[providerDefaultKey] = providerId
        }
    }

    suspend fun saveProviderOrder(ids: List<String>) {
        dataStore.edit { it[providerOrderKey] = ids.distinct().joinToString("\n") }
    }

    suspend fun saveModelOrder(providerId: String, ids: List<String>) {
        dataStore.edit { it[stringPreferencesKey(modelOrderPrefix + providerId)] = ids.distinct().joinToString("\n") }
    }

    val settings: Flow<AppSettings> = dataStore.data
        .map<Preferences, Preferences?> { it }
        .catch { e -> if (e is IOException) emit(null) else throw e }
        .map { read ->
            val p = read ?: emptyPreferences()
            AppSettings(
                themeMode = p[KEY_THEME] ?: AppSettings.DEFAULT.themeMode,
                dynamicColor = p[KEY_DYNAMIC] ?: AppSettings.DEFAULT.dynamicColor,
                liquidGlassEnabled = p[KEY_LIQUID_GLASS] ?: AppSettings.DEFAULT.liquidGlassEnabled,
                runGlowEnabled = p[KEY_RUN_GLOW_ENABLED] ?: AppSettings.DEFAULT.runGlowEnabled,
                runGlowIntensity = p[KEY_RUN_GLOW_INTENSITY]?.takeIf { it in RUN_GLOW_INTENSITIES }
                    ?: AppSettings.DEFAULT.runGlowIntensity,
                homeTouchGlowEnabled = p[KEY_HOME_TOUCH_GLOW_ENABLED] ?: AppSettings.DEFAULT.homeTouchGlowEnabled,
                chatPetEnabled = p[KEY_CHAT_PET_ENABLED] ?: AppSettings.DEFAULT.chatPetEnabled,
                language = p[KEY_LANGUAGE] ?: AppSettings.DEFAULT.language,
                // 存进去之前已钳制；这里再钳一次，防手改/旧版本留下的越界值。
                contextLimit = ContextLimit.clamp(p[KEY_CONTEXT] ?: AppSettings.DEFAULT.contextLimit),
                defaultThinkingLevel = p[KEY_THINKING] ?: AppSettings.DEFAULT.defaultThinkingLevel,
                deepSeekToolsEnabled = p[KEY_DEEPSEEK_TOOLS] ?: AppSettings.DEFAULT.deepSeekToolsEnabled,
                deepSeekToolsForOtherModels =
                    p[KEY_DEEPSEEK_TOOLS_OTHER] ?: AppSettings.DEFAULT.deepSeekToolsForOtherModels,
                defaultAssistantId = p[KEY_DEFAULT_ASSISTANT] ?: AppSettings.DEFAULT.defaultAssistantId,
                promptMode = p[KEY_PROMPT_MODE] ?: AppSettings.DEFAULT.promptMode,
                deepSeekContextLimit = p[KEY_DEEPSEEK_CONTEXT] ?: AppSettings.DEFAULT.deepSeekContextLimit,
                onlineContextLimit = p[KEY_ONLINE_CONTEXT] ?: AppSettings.DEFAULT.onlineContextLimit,
                localContextLimit = p[KEY_LOCAL_CONTEXT] ?: AppSettings.DEFAULT.localContextLimit,
                onlineThinkingLevel = p[KEY_ONLINE_THINKING] ?: AppSettings.DEFAULT.onlineThinkingLevel,
                geekSystemPrompt = p[KEY_GEEK_PROMPT] ?: AppSettings.DEFAULT.geekSystemPrompt,
                geekSkills = p[KEY_GEEK_SKILLS] ?: AppSettings.DEFAULT.geekSkills,
                geekTools = p[KEY_GEEK_TOOLS] ?: AppSettings.DEFAULT.geekTools,
                standardTools = p[KEY_STANDARD_TOOLS] ?: AppSettings.DEFAULT.standardTools,
                minimalTools = p[KEY_MINIMAL_TOOLS] ?: AppSettings.DEFAULT.minimalTools,
                customSkillsJson = p[KEY_CUSTOM_SKILLS] ?: AppSettings.DEFAULT.customSkillsJson,
                mcpServersJson = p[KEY_MCP_SERVERS] ?: AppSettings.DEFAULT.mcpServersJson,
                mcpDisabledTools = p[KEY_MCP_DISABLED_TOOLS] ?: AppSettings.DEFAULT.mcpDisabledTools,
                localContentPrivacy = if (read == null) LocalContentPrivacy.LOCAL_ONLY else LocalContentPrivacy.fromStorage(p[KEY_LOCAL_CONTENT_PRIVACY]),
                localContentPrivacyReadable = read != null,
                localContentPrivacyRevision = p[KEY_LOCAL_CONTENT_PRIVACY_REVISION] ?: 0L,
                localContentPrivacyExplicit = LocalContentPrivacy.entries.any { it.storageKey == p[KEY_LOCAL_CONTENT_PRIVACY] },
                meetingCloudAudioEnabled = read != null && (p[KEY_MEETING_CLOUD_AUDIO] ?: AppSettings.DEFAULT.meetingCloudAudioEnabled),
                webSearchMode = p[KEY_WEB_SEARCH_MODE] ?: AppSettings.DEFAULT.webSearchMode,
                webSearchProvider = p[KEY_WEB_SEARCH_PROVIDER] ?: AppSettings.DEFAULT.webSearchProvider,
                webSearchEndpoint = p[KEY_WEB_SEARCH_ENDPOINT] ?: AppSettings.DEFAULT.webSearchEndpoint,
                webSearchKeyRef = p[KEY_WEB_SEARCH_KEY_REF] ?: AppSettings.DEFAULT.webSearchKeyRef,
                audioProviderId = p[KEY_AUDIO_PROVIDER] ?: AppSettings.DEFAULT.audioProviderId,
                asrModel = p[KEY_ASR_MODEL] ?: AppSettings.DEFAULT.asrModel,
                ttsModel = p[KEY_TTS_MODEL] ?: AppSettings.DEFAULT.ttsModel,
                ttsVoice = p[KEY_TTS_VOICE] ?: AppSettings.DEFAULT.ttsVoice,
                ttsBackend = p[KEY_TTS_BACKEND] ?: AppSettings.DEFAULT.ttsBackend,
                ttsBackendExplicit = p[KEY_TTS_BACKEND] != null,
                qwenTtsVoice = p[KEY_QWEN_TTS_VOICE] ?: AppSettings.DEFAULT.qwenTtsVoice,
                dictationStreamingOnly = p[KEY_DICTATION_STREAMING_ONLY] ?: false,
                dictationAutoSend = p[KEY_DICTATION_AUTO_SEND] ?: false,
                realtimeDictation = realtime(p),
                localDictationRoute = localRoute(p),
                defaultDictationRoute = defaultRoute(p),
            )
        }

    val localImageNonCommercial: Flow<Boolean> = dataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { it[KEY_LOCAL_IMAGE_NON_COMMERCIAL] == true }

    suspend fun setLocalImageNonCommercial(confirmed: Boolean) {
        dataStore.edit { it[KEY_LOCAL_IMAGE_NON_COMMERCIAL] = confirmed }
    }

    /** Version of the usage agreement the user accepted; 0 when never accepted. */
    val acceptedAgreementVersion: Flow<Int> = dataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { it[KEY_AGREEMENT_VERSION] ?: 0 }

    /** Accepting the agreement also covers the on-device image model's non-commercial terms. */
    suspend fun acceptAgreement(version: Int) {
        dataStore.edit {
            it[KEY_AGREEMENT_VERSION] = version
            it[KEY_LOCAL_IMAGE_NON_COMMERCIAL] = true
        }
    }

    val interpretSettings: Flow<InterpretSettings> = dataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { preferences ->
            InterpretSettings(
                pair = InterpretPair.fromStoredName(preferences[KEY_INTERPRET_PAIR]),
                route = InterpretRoutePreference.entries.firstOrNull { it.name == preferences[KEY_INTERPRET_ROUTE] }
                    ?: InterpretRoutePreference.LOCAL,
                maxMinutes = preferences[KEY_INTERPRET_MINUTES]?.takeIf { it in InterpretSettings.DURATION_RANGE } ?: 30,
            )
        }

    suspend fun setInterpretPair(pair: InterpretPair) { dataStore.edit { it[KEY_INTERPRET_PAIR] = pair.name } }
    suspend fun setInterpretRoute(route: InterpretRoutePreference) { dataStore.edit { it[KEY_INTERPRET_ROUTE] = route.name } }
    suspend fun setInterpretMaxMinutes(minutes: Int) {
        require(minutes in InterpretSettings.DURATION_RANGE)
        dataStore.edit { it[KEY_INTERPRET_MINUTES] = minutes }
    }

    /** Independent, default-off permission to OFFER a cloud route, not upload consent. */
    val cloudDictationEnabled: Flow<Boolean> = dataStore.data
        .map { it[KEY_CLOUD_DICTATION] == true }
        .catch { if (it is CancellationException) throw it else emit(false) }

    suspend fun setDictationStreamingOnly(enabled: Boolean) {
        dataStore.edit { it[KEY_DICTATION_STREAMING_ONLY] = enabled }
    }

    suspend fun setDictationAutoSend(enabled: Boolean) {
        dataStore.edit { it[KEY_DICTATION_AUTO_SEND] = enabled }
    }

    suspend fun setDefaultDictationRoute(route: DictationRoutePreference) {
        dataStore.edit {
            require(route != DictationRoutePreference.CLOUD_REALTIME || realtime(it).configured)
            it[KEY_DEFAULT_DICTATION_ROUTE] = route.wireKey
            if (route.isLocal) it[KEY_LOCAL_DICTATION_ROUTE] = route.wireKey
        }
    }

    val realtimeDictation: Flow<RealtimeDictationSettings> = settings.map { it.realtimeDictation }

    suspend fun readRealtimeDictation() = realtime(dataStore.data.first())

    suspend fun setRealtimeBillingAccepted(accepted: Boolean) {
        dataStore.edit {
            it[KEY_REALTIME_BILLING] = accepted
            if (!accepted) clearRealtimeDefault(it)
        }
    }

    suspend fun setRealtimeWorkspace(workspace: String) {
        dataStore.edit { it[KEY_REALTIME_WORKSPACE] = workspace }
    }

    suspend fun replaceRealtimeKeyRef(ref: String?): String? {
        var previous: String? = null
        dataStore.edit {
            previous = it[KEY_REALTIME_KEY_REF]
            if (ref == null) {
                it.remove(KEY_REALTIME_KEY_REF)
                clearRealtimeDefault(it)
            } else it[KEY_REALTIME_KEY_REF] = ref
        }
        return previous
    }

    /** Charge a reservation before any I/O to the provider. Process death cannot undercount. */
    suspend fun reserveRealtime(expected: RealtimeDictationSettings, limits: RealtimeDictationLimits): RealtimeReservation? {
        var result: RealtimeReservation? = null
        dataStore.edit {
            val current = realtime(it)
            val available = minOf(limits.sessionMs, limits.totalMs - current.usedMs)
            if (available > 0 && current.sameRecipient(expected) && current.configured) {
                result = RealtimeReservation(available, it[KEY_REALTIME_USAGE_GENERATION] ?: 0L)
                it[KEY_REALTIME_USAGE] = current.usedMs + available
            }
        }
        return result
    }

    suspend fun settleRealtime(reservation: RealtimeReservation, elapsedMs: Long) {
        if (!reservation.claimSettlement()) return
        dataStore.edit {
            if ((it[KEY_REALTIME_USAGE_GENERATION] ?: 0L) == reservation.generation) {
                val unused = reservation.ms - elapsedMs.coerceIn(0, reservation.ms)
                it[KEY_REALTIME_USAGE] = (realtime(it).usedMs - unused).coerceAtLeast(0)
            }
        }
    }

    suspend fun resetRealtimeUsage() {
        dataStore.edit {
            it[KEY_REALTIME_USAGE] = 0L
            it[KEY_REALTIME_USAGE_GENERATION] = (it[KEY_REALTIME_USAGE_GENERATION] ?: 0L) + 1
        }
    }

    private fun realtime(p: Preferences) = RealtimeDictationSettings(
        p[KEY_REALTIME_BILLING] == true, p[KEY_REALTIME_WORKSPACE].orEmpty(),
        p[KEY_REALTIME_KEY_REF], (p[KEY_REALTIME_USAGE] ?: 0).coerceAtLeast(0),
    )

    private fun clearRealtimeDefault(p: androidx.datastore.preferences.core.MutablePreferences) {
        if (p[KEY_DEFAULT_DICTATION_ROUTE] == DictationRoutePreference.CLOUD_REALTIME.wireKey) {
            p[KEY_DEFAULT_DICTATION_ROUTE] = localRoute(p).wireKey
        }
    }

    private fun localRoute(p: Preferences) =
        DictationRoutePreference.fromWireKey(p[KEY_LOCAL_DICTATION_ROUTE] ?: p[KEY_DEFAULT_DICTATION_ROUTE])
            .takeIf { it.isLocal } ?: DictationRoutePreference.SYSTEM

    private fun defaultRoute(p: Preferences) = DictationRoutePreference.fromWireKey(p[KEY_DEFAULT_DICTATION_ROUTE]).let {
        if (it == DictationRoutePreference.CLOUD_REALTIME && !realtime(p).configured) localRoute(p) else it
    }

    suspend fun setMeetingCloudAudioEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_MEETING_CLOUD_AUDIO] = enabled }
    }

    suspend fun setLocalContentPrivacy(mode: LocalContentPrivacy) {
        dataStore.edit {
            if (it[KEY_LOCAL_CONTENT_PRIVACY] != mode.storageKey) {
                it[KEY_LOCAL_CONTENT_PRIVACY_REVISION] = (it[KEY_LOCAL_CONTENT_PRIVACY_REVISION] ?: 0L) + 1
            }
            it[KEY_LOCAL_CONTENT_PRIVACY] = mode.storageKey
        }
    }

    suspend fun setCloudDictationEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_CLOUD_DICTATION] = enabled }
    }

    /** One fresh settings snapshot. A missing/disabled switch cannot expose a recipient. */
    suspend fun readCloudDictationAsrSettings(): AsrSettings? = dataStore.data.first().let { p ->
        if (p[KEY_CLOUD_DICTATION] != true) null else AsrSettings(
            p[KEY_AUDIO_PROVIDER] ?: AppSettings.DEFAULT.audioProviderId,
            p[KEY_ASR_MODEL] ?: AppSettings.DEFAULT.asrModel,
        )
    }

    data class AsrSettings(val audioProviderId: String, val asrModel: String)

    /** Exact ASR preferences for recipient binding: unlike [settings], do not mask a read error. */
    suspend fun readAsrSettings(): AsrSettings = dataStore.data.first().let { p ->
        AsrSettings(
            p[KEY_AUDIO_PROVIDER] ?: AppSettings.DEFAULT.audioProviderId,
            p[KEY_ASR_MODEL] ?: AppSettings.DEFAULT.asrModel,
        )
    }

    suspend fun setThemeMode(mode: String) {
        dataStore.edit { it[KEY_THEME] = mode }
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        dataStore.edit { it[KEY_DYNAMIC] = enabled }
    }

    suspend fun setLiquidGlassEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_LIQUID_GLASS] = enabled }
    }

    suspend fun setRunGlowEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_RUN_GLOW_ENABLED] = enabled }
    }

    suspend fun setRunGlowIntensity(intensity: String) {
        require(intensity in RUN_GLOW_INTENSITIES)
        dataStore.edit { it[KEY_RUN_GLOW_INTENSITY] = intensity }
    }

    suspend fun setHomeTouchGlowEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_HOME_TOUCH_GLOW_ENABLED] = enabled }
    }

    suspend fun setChatPetEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_CHAT_PET_ENABLED] = enabled }
    }

    suspend fun setLanguage(language: String) {
        dataStore.edit { it[KEY_LANGUAGE] = language }
    }

    suspend fun setContextLimit(value: Int) {
        dataStore.edit { it[KEY_CONTEXT] = ContextLimit.clamp(value) }
    }

    suspend fun setDefaultThinkingLevel(wireKey: String) {
        dataStore.edit { it[KEY_THINKING] = wireKey }
    }

    suspend fun setDeepSeekToolsEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_DEEPSEEK_TOOLS] = enabled }
    }

    suspend fun setDeepSeekToolsForOtherModels(enabled: Boolean) {
        dataStore.edit { it[KEY_DEEPSEEK_TOOLS_OTHER] = enabled }
    }

    suspend fun setDefaultAssistant(id: String?) {
        dataStore.edit {
            if (id.isNullOrBlank()) it.remove(KEY_DEFAULT_ASSISTANT) else it[KEY_DEFAULT_ASSISTANT] = id
        }
    }

    suspend fun setPromptMode(mode: String) {
        dataStore.edit { it[KEY_PROMPT_MODE] = mode }
    }

    suspend fun setDeepSeekContextLimit(value: Int) {
        dataStore.edit { it[KEY_DEEPSEEK_CONTEXT] = ContextPresets.nearest(value, ContextPresets.DEEPSEEK) }
    }

    suspend fun setOnlineContextLimit(value: Int) {
        dataStore.edit { it[KEY_ONLINE_CONTEXT] = ContextPresets.nearest(value, ContextPresets.ONLINE) }
    }

    suspend fun setLocalContextLimit(value: Int) {
        dataStore.edit { it[KEY_LOCAL_CONTEXT] = ContextPresets.nearest(value, ContextPresets.LOCAL) }
    }

    suspend fun setOnlineThinkingLevel(wireKey: String) {
        dataStore.edit { it[KEY_ONLINE_THINKING] = wireKey }
    }

    suspend fun setGeekSystemPrompt(value: String) {
        dataStore.edit { it[KEY_GEEK_PROMPT] = value }
    }

    suspend fun setGeekSkills(value: String) {
        dataStore.edit { it[KEY_GEEK_SKILLS] = value }
    }

    suspend fun setModeTools(mode: dev.aiharness.core.engine.PromptMode, value: String) {
        val key = when (mode) {
            dev.aiharness.core.engine.PromptMode.STANDARD -> KEY_STANDARD_TOOLS
            dev.aiharness.core.engine.PromptMode.MINIMAL -> KEY_MINIMAL_TOOLS
            dev.aiharness.core.engine.PromptMode.GEEK -> KEY_GEEK_TOOLS
            dev.aiharness.core.engine.PromptMode.AUTO -> error("Auto uses the model's mode")
        }
        dataStore.edit { if (value.isBlank()) it.remove(key) else it[key] = value }
    }

    suspend fun setCustomSkillsJson(value: String) {
        dataStore.edit { it[KEY_CUSTOM_SKILLS] = value }
    }

    suspend fun updateMcpServersJson(transform: (String) -> String?): Boolean {
        var updated = false
        dataStore.edit { preferences ->
            val raw = preferences[KEY_MCP_SERVERS] ?: AppSettings.DEFAULT.mcpServersJson
            val next = transform(raw)
            updated = next != null
            if (next != null) preferences[KEY_MCP_SERVERS] = next
        }
        return updated
    }

    suspend fun updateMcpDisabledTools(transform: (String) -> String) {
        dataStore.edit { preferences ->
            preferences[KEY_MCP_DISABLED_TOOLS] = transform(preferences[KEY_MCP_DISABLED_TOOLS].orEmpty())
        }
    }

    suspend fun setWebSearchMode(value: String) {
        dataStore.edit { it[KEY_WEB_SEARCH_MODE] = value }
    }

    suspend fun setWebSearchProvider(value: String) {
        dataStore.edit { it[KEY_WEB_SEARCH_PROVIDER] = value }
    }

    suspend fun setWebSearchEndpoint(value: String) {
        dataStore.edit { it[KEY_WEB_SEARCH_ENDPOINT] = value }
    }

    suspend fun setWebSearchKeyRef(value: String) {
        dataStore.edit {
            if (value.isBlank()) it.remove(KEY_WEB_SEARCH_KEY_REF) else it[KEY_WEB_SEARCH_KEY_REF] = value
        }
    }

    suspend fun setAudioProviderId(value: String) {
        dataStore.edit {
            if (value.isBlank()) it.remove(KEY_AUDIO_PROVIDER) else it[KEY_AUDIO_PROVIDER] = value
        }
    }

    suspend fun setAsrModel(value: String) {
        dataStore.edit { it[KEY_ASR_MODEL] = value.trim().ifBlank { "whisper-1" } }
    }

    suspend fun setTtsModel(value: String) {
        dataStore.edit { it[KEY_TTS_MODEL] = value.trim().ifBlank { "tts-1" } }
    }

    suspend fun setTtsBackend(value:String){require(value in setOf("online","qwen3-local"));dataStore.edit{it[KEY_TTS_BACKEND]=value}}

    suspend fun setQwenTtsVoice(value:String){require(dev.aiharness.core.engine.Qwen3TtsVoices.all.any{it.id==value});dataStore.edit{it[KEY_QWEN_TTS_VOICE]=value}}

    suspend fun setTtsVoice(value: String) {
        dataStore.edit { it[KEY_TTS_VOICE] = value.trim().ifBlank { "alloy" } }
    }

    /** Apply a spoken video preference change atomically; credentials are never accepted here. */
    suspend fun configureTts(backend:String?=null,localVoice:String?=null,cloudVoice:String?=null,cloudModel:String?=null,providerId:String?=null){
        require(backend==null || backend in setOf("online","qwen3-local"))
        require(localVoice==null || dev.aiharness.core.engine.Qwen3TtsVoices.all.any{it.id==localVoice})
        require(cloudVoice==null || cloudVoice.isNotBlank() && cloudVoice.length<=200)
        require(cloudModel==null || cloudModel.isNotBlank() && cloudModel.length<=200)
        require(providerId==null || providerId.length<=200)
        dataStore.edit{p->
            backend?.let{p[KEY_TTS_BACKEND]=it};localVoice?.let{p[KEY_QWEN_TTS_VOICE]=it}
            cloudVoice?.let{p[KEY_TTS_VOICE]=it.trim()};cloudModel?.let{p[KEY_TTS_MODEL]=it.trim()}
            providerId?.let{if(it.isBlank())p.remove(KEY_AUDIO_PROVIDER)else p[KEY_AUDIO_PROVIDER]=it}
        }
    }

    companion object {
        private val KEY_SESSION_GROUPING = booleanPreferencesKey("session_grouping_enabled")
        private val KEY_SESSION_FLAT_SORT = stringPreferencesKey("session_flat_sort")
        private val KEY_SESSION_COLLAPSED_GROUPS = stringSetPreferencesKey("session_collapsed_group_ids")
        private val KEY_THEME = stringPreferencesKey("theme_mode")
        private val KEY_DYNAMIC = booleanPreferencesKey("dynamic_color")
        private val KEY_LIQUID_GLASS = booleanPreferencesKey("liquid_glass_enabled")
        private val KEY_RUN_GLOW_ENABLED = booleanPreferencesKey("run_glow_enabled")
        private val KEY_RUN_GLOW_INTENSITY = stringPreferencesKey("run_glow_intensity")
        private val KEY_HOME_TOUCH_GLOW_ENABLED = booleanPreferencesKey("home_touch_glow_enabled")
        private val KEY_CHAT_PET_ENABLED = booleanPreferencesKey("chat_pet_enabled")
        private val RUN_GLOW_INTENSITIES = setOf("low", "medium", "high")
        private val KEY_LANGUAGE = stringPreferencesKey("language")
        private val KEY_CONTEXT = intPreferencesKey("context_limit")
        private val KEY_THINKING = stringPreferencesKey("default_thinking_level")
        private val KEY_DEEPSEEK_TOOLS = booleanPreferencesKey("deepseek_tools_enabled")
        private val KEY_DEEPSEEK_TOOLS_OTHER = booleanPreferencesKey("deepseek_tools_for_other_models")
        private val KEY_DEFAULT_ASSISTANT = stringPreferencesKey("default_assistant_id")
        private val KEY_PROMPT_MODE = stringPreferencesKey("prompt_mode")
        private val KEY_DEEPSEEK_CONTEXT = intPreferencesKey("deepseek_context_limit")
        private val KEY_ONLINE_CONTEXT = intPreferencesKey("online_context_limit")
        private val KEY_LOCAL_CONTEXT = intPreferencesKey("local_context_limit")
        private val KEY_ONLINE_THINKING = stringPreferencesKey("online_thinking_level")
        private val KEY_GEEK_PROMPT = stringPreferencesKey("geek_system_prompt")
        private val KEY_GEEK_SKILLS = stringPreferencesKey("geek_skills")
        private val KEY_GEEK_TOOLS = stringPreferencesKey("geek_tools")
        private val KEY_STANDARD_TOOLS = stringPreferencesKey("standard_tools")
        private val KEY_MINIMAL_TOOLS = stringPreferencesKey("minimal_tools")
        private val KEY_CUSTOM_SKILLS = stringPreferencesKey("custom_skills_json")
        private val KEY_MCP_SERVERS = stringPreferencesKey("mcp_servers_json")
        private val KEY_MCP_DISABLED_TOOLS = stringPreferencesKey("mcp_disabled_tools")
        private val KEY_WEB_SEARCH_MODE = stringPreferencesKey("web_search_mode")
        private val KEY_WEB_SEARCH_PROVIDER = stringPreferencesKey("web_search_provider")
        private val KEY_WEB_SEARCH_ENDPOINT = stringPreferencesKey("web_search_endpoint")
        private val KEY_WEB_SEARCH_KEY_REF = stringPreferencesKey("web_search_key_ref")
        private val KEY_AUDIO_PROVIDER = stringPreferencesKey("audio_provider_id")
        private val KEY_DICTATION_STREAMING_ONLY = booleanPreferencesKey("chat_dictation_streaming_only")
        private val KEY_DICTATION_AUTO_SEND = booleanPreferencesKey("chat_dictation_auto_send")
        private val KEY_LOCAL_DICTATION_ROUTE = stringPreferencesKey("chat_local_dictation_route")
        private val KEY_REALTIME_BILLING = booleanPreferencesKey("realtime_dictation_billing")
        private val KEY_REALTIME_WORKSPACE = stringPreferencesKey("realtime_dictation_workspace")
        private val KEY_REALTIME_KEY_REF = stringPreferencesKey("realtime_dictation_key_ref")
        private val KEY_REALTIME_USAGE = longPreferencesKey("realtime_dictation_usage_ms")
        private val KEY_REALTIME_USAGE_GENERATION = longPreferencesKey("realtime_dictation_usage_generation")
        private val KEY_DEFAULT_DICTATION_ROUTE = stringPreferencesKey("chat_default_dictation_route")
        private val KEY_LOCAL_IMAGE_NON_COMMERCIAL = booleanPreferencesKey("local_image_non_commercial")
        private val KEY_INTERPRET_PAIR = stringPreferencesKey("interpret_default_pair")
        private val KEY_INTERPRET_ROUTE = stringPreferencesKey("interpret_default_route")
        private val KEY_INTERPRET_MINUTES = intPreferencesKey("interpret_max_minutes")
        private val KEY_AGREEMENT_VERSION = intPreferencesKey("usage_agreement_version")
        private val KEY_MEETING_CLOUD_AUDIO = booleanPreferencesKey("meeting_cloud_audio_enabled")
        private val KEY_LOCAL_CONTENT_PRIVACY_REVISION = longPreferencesKey("local_content_privacy_revision")
        private val KEY_LOCAL_CONTENT_PRIVACY = stringPreferencesKey("local_content_privacy")
        private val KEY_CLOUD_DICTATION = booleanPreferencesKey("chat_cloud_dictation_enabled")
        private val KEY_ASR_MODEL = stringPreferencesKey("asr_model")
        private val KEY_TTS_MODEL = stringPreferencesKey("tts_model")
        private val KEY_TTS_VOICE = stringPreferencesKey("tts_voice")
        private val KEY_TTS_BACKEND = stringPreferencesKey("tts_backend")
        private val KEY_QWEN_TTS_VOICE = stringPreferencesKey("qwen_tts_voice")

        fun create(context: Context): SettingsStore =
            SettingsStore(context.applicationContext.settingsDataStore)
    }
}