package dev.aiharness.feature.providers

import dev.aiharness.core.data.db.ModelDao
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.settings.ProviderGenerationOptions
import kotlinx.coroutines.flow.Flow

/** UI 依赖的最小数据接口；实现见 [RoomProvidersStore]，测试用内存 fake。 */
interface ProvidersStore {
    val preferences: Flow<dev.aiharness.core.data.settings.ProviderPreferences>
        get() = kotlinx.coroutines.flow.flowOf(dev.aiharness.core.data.settings.ProviderPreferences())
    suspend fun setDefault(providerId: String, modelId: String? = null) = Unit
    suspend fun reorderProviders(ids: List<String>) = Unit
    suspend fun reorderModels(providerId: String, ids: List<String>) = Unit
    fun observeProviders(): Flow<List<ProviderEntity>>
    fun observeModels(providerId: String): Flow<List<ModelEntity>>
    suspend fun providerById(id: String): ProviderEntity?
    suspend fun saveProvider(
        id: String?,
        name: String,
        apiType: String,
        baseUrl: String,
        apiKey: String?,
        updateGeneration: (ProviderGenerationOptions) -> ProviderGenerationOptions,
    ): ProviderEntity

    suspend fun deleteProvider(provider: ProviderEntity)
    suspend fun apiKeyFor(provider: ProviderEntity): String?
    suspend fun insertModels(models: List<ModelEntity>)
    suspend fun updateModel(model: ModelEntity)
    suspend fun deleteModel(model: ModelEntity)
}

class RoomProvidersStore(
    private val repository: ProviderRepository,
    private val modelDao: ModelDao,
    private val settings: dev.aiharness.core.data.settings.SettingsStore,
) : ProvidersStore {
    override val preferences get() = repository.preferences
    override suspend fun setDefault(providerId: String, modelId: String?) = settings.setProviderDefault(providerId, modelId)
    override suspend fun reorderProviders(ids: List<String>) = settings.saveProviderOrder(ids)
    override suspend fun reorderModels(providerId: String, ids: List<String>) = settings.saveModelOrder(providerId, ids)

    override fun observeProviders(): Flow<List<ProviderEntity>> = repository.observeProviders()

    override fun observeModels(providerId: String): Flow<List<ModelEntity>> =
        repository.observeModels(providerId)

    override suspend fun providerById(id: String): ProviderEntity? = repository.byId(id)

    override suspend fun saveProvider(
        id: String?,
        name: String,
        apiType: String,
        baseUrl: String,
        apiKey: String?,
        updateGeneration: (ProviderGenerationOptions) -> ProviderGenerationOptions,
    ): ProviderEntity = repository.save(
        name = name,
        apiType = apiType,
        baseUrl = baseUrl,
        apiKey = apiKey,
        id = id,
        updateGeneration = updateGeneration,
    )

    override suspend fun deleteProvider(provider: ProviderEntity) = repository.delete(provider)

    override suspend fun apiKeyFor(provider: ProviderEntity): String? = repository.apiKeyFor(provider)

    override suspend fun insertModels(models: List<ModelEntity>) = modelDao.insertAll(models)

    override suspend fun updateModel(model: ModelEntity) = modelDao.update(model)

    override suspend fun deleteModel(model: ModelEntity) = modelDao.delete(model)
}
