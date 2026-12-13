package dev.aiharness.feature.providers

import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.engine.ModelCapabilities
import dev.aiharness.core.engine.ModelCapabilitiesJson
import dev.aiharness.core.engine.ThinkingForm
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.engine.cloud.DeepSeekApi
import dev.aiharness.engine.cloud.DiscoveredModel
import dev.aiharness.engine.cloud.DiscoveryResult

/** 表单/操作错误码；UI 负责映射为本地化文案，ViewModel 不持有资源。 */
enum class ProviderFormError {
    NAME_REQUIRED,
    BASE_URL_INVALID,
    DISCOVERY_FAILED,
    SAVE_FAILED,
    API_KEY_REQUIRED,
    MODEL_REQUIRED,
    INVALID_NUMBER,
    INVALID_GENERATION,
    LOAD_FAILED,
}

fun DeepSeekApi.Balance.toUi(): DeepSeekBalanceUi = DeepSeekBalanceUi(
    total = total.orEmpty(),
    currency = currency,
    available = available,
)

data class DeepSeekBalanceUi(
    val total: String,
    val currency: String?,
    val available: Boolean,
) {
    val label: String get() = listOfNotNull(currency, total.takeIf { it.isNotBlank() })
        .joinToString(" ")
}

data class ProviderRow(
    val provider: ProviderEntity,
    val modelCount: Int,
    val balance: DeepSeekBalanceUi? = null,
)

data class ProviderEditorState(
    val presetId: String? = null,
    val choosingPreset: Boolean = false,
    val advanced: Boolean = true,
    val id: String? = null,
    val name: String = "",
    val apiType: String = ProviderRepository.API_OPENAI,
    val baseUrl: String = "",
    val savedBaseUrl: String? = null,
    val savedApiType: String? = null,
    val suggestedAddressApplied: Boolean = false,
    val apiKey: String = "",
    val existingKey: Boolean = false,
    val generation: Map<GenerationField, String> = emptyMap(),
    val generationExpanded: Boolean = false,
    val pendingProviderId: String? = null,
    val existingModelIds: Set<String> = emptySet(),
    val discovering: Boolean = false,
    val saving: Boolean = false,
    val discovery: DiscoveryResult? = null,
    val selected: Set<String> = emptySet(),
    val manualInput: String = "",
    val error: ProviderFormError? = null,
) {
    val isEditing: Boolean get() = id != null
    internal val requestBaseUrl: String get() {
        val typed = baseUrl.trim()
        if (savedBaseUrl?.let { ProviderRepository.sameBaseUrl(it, typed) } == true) return typed
        return matchOfficialBaseUrl(typed, apiType)
    }
    internal val addressChanged: Boolean get() = savedBaseUrl?.let {
        !ProviderRepository.sameBaseUrl(it, requestBaseUrl)
    } ?: false
}

data class DiscoveryUiState(
    val discovering: Boolean = false,
    val result: DiscoveryResult? = null,
    val selected: Set<String> = emptySet(),
    val manualInput: String = "",
    val error: ProviderFormError? = null,
    val saving: Boolean = false,
)

data class CapabilityEditorState(
    val modelId: String,
    val modelRef: String,
    val displayName: String,
    val contextWindow: String,
    val maxOutput: String,
    val vision: Boolean,
    val audioIn: Boolean,
    val fileIn: Boolean,
    val tools: Boolean,
    val form: ThinkingForm,
    val levels: Set<ThinkingLevel>,
    val defaultLevel: ThinkingLevel,
    val error: ProviderFormError? = null,
    val saving: Boolean = false,
)

data class ModelsUiState(
    val provider: ProviderEntity? = null,
    val models: List<ModelEntity> = emptyList(),
    val addOpen: Boolean = false,
    val discovery: DiscoveryUiState = DiscoveryUiState(),
    val capability: CapabilityEditorState? = null,
    val banner: ProviderFormError? = null,
    val balance: DeepSeekBalanceUi? = null,
    val syncing: Boolean = false,
    val syncResult: DeepSeekSyncService.Outcome? = null,
    val syncError: String? = null,
)

/** 模型能力摘要（列表展示用，不参与业务判断）。 */
fun ModelCapabilities.summary(): String {
    val parts = buildList {
        contextWindow?.let { add("${it / 1024}K ctx") }
        if (vision) add("vision")
        if (audioIn) add("audio")
        if (fileIn) add("file")
        if (tools) add("tools")
        if (thinking.supported) add("thinking:${thinking.form.name.lowercase()}")
    }
    return if (parts.isEmpty()) "—" else parts.joinToString(" · ")
}

/** 发现结果 → 待添加模型；调用方负责按 modelId 去重。 */
fun DiscoveredModel.toModelEntity(
    providerId: String,
    capabilities: ModelCapabilities,
    now: Long,
    entityId: String,
): ModelEntity = ModelEntity(
    id = entityId,
    providerId = providerId,
    modelId = this.id,
    displayName = this.displayName ?: this.id,
    capabilitiesJson = ModelCapabilitiesJson.encode(capabilities),
    addedAt = now,
)
