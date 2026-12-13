package dev.aiharness.feature.providers

import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.settings.ProviderGenerationOptions
import dev.aiharness.core.engine.ModelCapabilities
import dev.aiharness.engine.cloud.DiscoveredModel
import dev.aiharness.engine.cloud.DiscoveryResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.io.IOException

class FakeProvidersStore : ProvidersStore {

    val providers = MutableStateFlow<List<ProviderEntity>>(emptyList())
    val models = MutableStateFlow<Map<String, List<ModelEntity>>>(emptyMap())
    val vault = mutableMapOf<String, String>()
    private var counter = 0

    override fun observeProviders(): Flow<List<ProviderEntity>> = providers

    override fun observeModels(providerId: String): Flow<List<ModelEntity>> =
        models.map { it[providerId].orEmpty() }

    override suspend fun providerById(id: String): ProviderEntity? =
        providers.value.firstOrNull { it.id == id }

    override suspend fun saveProvider(
        id: String?,
        name: String,
        apiType: String,
        baseUrl: String,
        apiKey: String?,
        updateGeneration: (ProviderGenerationOptions) -> ProviderGenerationOptions,
    ): ProviderEntity {
        val existing = id?.let { providerById(it) }
        val sameAddress = existing != null && ProviderRepository.sameBaseUrl(existing.baseUrl, baseUrl)
        val keyRef = if (!apiKey.isNullOrBlank()) {
            "k_${counter++}".also { vault[it] = apiKey }
        } else {
            existing?.keyRef?.takeIf { sameAddress }
        }
        val entity = ProviderEntity(
            id = id ?: "p_${counter++}",
            name = name,
            apiType = apiType,
            baseUrl = baseUrl.trimEnd('/'),
            keyRef = keyRef,
            headersJson = existing?.headersJson?.takeIf { sameAddress } ?: "{}",
            createdAt = existing?.createdAt ?: 1,
            generationOptions = updateGeneration(existing?.generationOptions ?: ProviderGenerationOptions()),
        )
        existing?.keyRef?.takeIf { it != keyRef }?.let { vault.remove(it) }
        providers.value = providers.value.filter { it.id != entity.id } + entity
        return entity
    }

    override suspend fun deleteProvider(provider: ProviderEntity) {
        providers.value = providers.value.filter { it.id != provider.id }
        models.value = models.value - provider.id
    }

    override suspend fun apiKeyFor(provider: ProviderEntity): String? =
        provider.keyRef?.let { vault[it] }

    override suspend fun insertModels(modelsToAdd: List<ModelEntity>) {
        val current = models.value.toMutableMap()
        modelsToAdd.forEach { model ->
            current[model.providerId] = (current[model.providerId].orEmpty()) + model
        }
        models.value = current
    }

    override suspend fun updateModel(model: ModelEntity) {
        val current = models.value.toMutableMap()
        current[model.providerId] = current[model.providerId].orEmpty()
            .map { if (it.id == model.id) model else it }
        models.value = current
    }

    override suspend fun deleteModel(model: ModelEntity) {
        val current = models.value.toMutableMap()
        current[model.providerId] = current[model.providerId].orEmpty().filter { it.id != model.id }
        models.value = current
    }

    fun seed(provider: ProviderEntity, models: List<ModelEntity> = emptyList()) {
        providers.value = providers.value + provider
        this.models.value = this.models.value + (provider.id to models)
    }
}

class FakeModelDiscoverer : ModelDiscoverer {

    var result: DiscoveryResult = DiscoveryResult()
    var fail: Boolean = false
    var lastBaseUrl: String? = null
    var lastApiType: String? = null
    var lastApiKey: String? = null

    override suspend fun discover(
        baseUrl: String,
        apiType: String,
        apiKey: String?,
    ): DiscoveryResult {
        lastBaseUrl = baseUrl
        lastApiType = apiType
        lastApiKey = apiKey
        if (fail) throw IOException("boom")
        return result
    }

    override fun capabilitiesFor(model: DiscoveredModel): ModelCapabilities =
        ModelCapabilities(tools = true)
}
