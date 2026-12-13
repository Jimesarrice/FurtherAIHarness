package dev.aiharness.core.data.repo

import dev.aiharness.core.data.db.ModelDao
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderDao
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.core.data.settings.ProviderGenerationOptions
import dev.aiharness.core.data.settings.ProviderGenerationSettings
import dev.aiharness.core.data.settings.ProviderPreferences
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.data.settings.inSavedOrder
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * 供应商/模型配置的写入边界（计划书 §4.1、§6.1）。
 *
 * 密钥明文只进 [SecretVault]，数据库只存 keyRef。原密钥只沿用到相同的 API 基址。
 */
class ProviderRepository(
    private val providerDao: ProviderDao,
    private val modelDao: ModelDao,
    private val vault: SecretVault,
    private val settings: SettingsStore? = null,
    private val generationSettings: ProviderGenerationSettings? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val writes = Mutex()
    val preferences = settings?.providerPreferences ?: flowOf(ProviderPreferences())
    private val generationOptions = generationSettings?.byProviderId ?: flowOf(emptyMap())

    fun observeProviders(): Flow<List<ProviderEntity>> =
        combine(providerDao.observeAll(), preferences, generationOptions) { rows, p, generation ->
            rows.inSavedOrder(p.providerOrder) { it.id }.map { row ->
                generation[row.id]?.let { row.copy(generationOptions = it) } ?: row
            }
        }.distinctUntilChanged()

    fun observeModels(providerId: String): Flow<List<ModelEntity>> =
        combine(modelDao.observeByProvider(providerId), preferences) { rows, p ->
            rows.inSavedOrder(p.modelOrders[providerId].orEmpty()) { it.id }
        }

    fun observeEnabledModels(): Flow<List<ModelEntity>> =
        combine(modelDao.observeEnabled(), preferences, providerDao.observeAll()) { rows, p, providers ->
            p.orderModels(rows, providers.map { it.id })
        }

    suspend fun byId(id: String): ProviderEntity? = writes.withLock {
        val row = providerDao.byId(id) ?: return@withLock null
        generationSettings?.read(id)?.let { row.copy(generationOptions = it) } ?: row
    }

    /** Update generation settings under the same lock as the provider row. An empty result clears them. */
    suspend fun save(
        name: String,
        apiType: String,
        baseUrl: String,
        apiKey: String? = null,
        id: String? = null,
        headersJson: String? = null,
        updateGeneration: ((ProviderGenerationOptions) -> ProviderGenerationOptions)? = null,
    ): ProviderEntity {
        require(name.isNotBlank()) { "供应商名称不能为空" }
        require(apiType in API_TYPES) { "未知 API 类型：$apiType" }
        val normalized = normalizeBaseUrl(baseUrl)
        require(normalized.startsWith("http://") || normalized.startsWith("https://")) {
            "baseUrl 必须以 http:// 或 https:// 开头"
        }
        check(updateGeneration == null || generationSettings != null) { "生成参数存储未配置" }
        return writes.withLock {
            val existing = id?.let { providerDao.byId(it) }
            val providerId = id ?: UUID.randomUUID().toString()
            val unchangedAddress = existing != null && sameBaseUrl(existing.baseUrl, normalized)
            val previousOptions = generationSettings?.read(providerId) ?: ProviderGenerationOptions()
            val generation = updateGeneration?.invoke(previousOptions) ?: previousOptions
            val newKey = apiKey?.takeUnless(String::isBlank)
            val newKeyRef = newKey?.let { vault.newKeyRef() }
            val row = ProviderEntity(
                id = providerId,
                name = name.trim(),
                apiType = apiType,
                baseUrl = normalized,
                keyRef = newKeyRef ?: existing?.keyRef?.takeIf { unchangedAddress },
                headersJson = headersJson ?: existing?.headersJson?.takeIf { unchangedAddress } ?: "{}",
                createdAt = existing?.createdAt ?: clock(),
                generationOptions = generation,
            )
            // Finish the DB/vault/DataStore changes together even if the caller leaves the screen.
            withContext(NonCancellable) {
                var optionsWritten = false
                try {
                    if (newKeyRef != null) vault.put(newKeyRef, newKey)
                    if (generation != previousOptions) {
                        generationSettings?.write(providerId, generation)
                        optionsWritten = true
                    }
                    if (existing == null) providerDao.insert(row) else providerDao.update(row)
                } catch (error: Exception) {
                    if (optionsWritten) runCatching { generationSettings?.write(providerId, previousOptions) }
                        .onFailure(error::addSuppressed)
                    newKeyRef?.let { runCatching { vault.delete(it) }.onFailure(error::addSuppressed) }
                    throw error
                }
                removeReplacedKey(existing?.keyRef, row.keyRef)
                row
            }
        }
    }

    /** A stale provider snapshot must never resolve a credential from a different address or keyRef. */
    suspend fun apiKeyFor(provider: ProviderEntity): String? {
        val ref = provider.keyRef ?: return null
        return writes.withLock {
            val current = providerDao.byId(provider.id) ?: return@withLock null
            if (current.keyRef == ref && sameBaseUrl(current.baseUrl, provider.baseUrl)) vault.get(ref) else null
        }
    }

    suspend fun clearApiKey(provider: ProviderEntity) = writes.withLock {
        val current = providerDao.byId(provider.id) ?: return@withLock
        withContext(NonCancellable) {
            providerDao.update(current.copy(keyRef = null))
            removeReplacedKey(current.keyRef, null)
        }
    }

    /** 删除供应商（models 由外键 CASCADE 清理），同时清理其密钥和生成参数。 */
    suspend fun delete(provider: ProviderEntity) = writes.withLock {
        val current = providerDao.byId(provider.id) ?: return@withLock
        val previousOptions = generationSettings?.read(current.id)
        withContext(NonCancellable) {
            if (previousOptions != null) generationSettings?.write(current.id, null)
            try {
                providerDao.delete(current)
            } catch (error: Exception) {
                if (previousOptions != null) runCatching { generationSettings?.write(current.id, previousOptions) }
                    .onFailure(error::addSuppressed)
                throw error
            }
            removeReplacedKey(current.keyRef, null)
        }
    }

    private suspend fun removeReplacedKey(oldRef: String?, newRef: String?) {
        // Once unlinked, the old reference cannot be resolved even if the vault cleanup fails.
        if (oldRef != null && oldRef != newRef) runCatching { vault.delete(oldRef) }
    }

    companion object {
        const val API_OPENAI = "openai"
        const val API_OPENAI_CHAT_COMPLETIONS = "openai_chat_completions"
        const val API_OPENAI_RESPONSES = "openai_responses"
        const val API_ANTHROPIC = "anthropic"
        const val API_GEMINI = "gemini"

        val OPENAI_API_TYPES = listOf(API_OPENAI, API_OPENAI_CHAT_COMPLETIONS, API_OPENAI_RESPONSES)
        val API_TYPES = OPENAI_API_TYPES + listOf(API_ANTHROPIC, API_GEMINI)

        fun sameBaseUrl(first: String, second: String): Boolean = normalizeBaseUrl(first) == normalizeBaseUrl(second)

        private fun normalizeBaseUrl(value: String): String = value.trim().trimEnd('/')
    }
}
