package dev.aiharness.feature.providers

import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.engine.CapabilitySource
import dev.aiharness.core.engine.ModelCapabilitiesJson
import dev.aiharness.engine.cloud.DeepSeekApi
import dev.aiharness.engine.cloud.DeepSeekSupport
import dev.aiharness.engine.cloud.DiscoveredModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * DeepSeek 官方供应商的模型同步：拉 /models 的完整元数据并合并进本地模型表。
 *
 * - 新模型插入（enabled=true）；已有模型只更新展示名/能力，保留用户的 enabled 与
 *   USER_MANUAL 能力覆盖；
 * - 远端暂时缺省的模型不从本地删除（避免网络抖动导致模型消失）；
 * - 不记录密钥，所有错误由调用方展示。
 */
@Singleton
class DeepSeekSyncService @Inject constructor(
    private val store: ProvidersStore,
    private val api: DeepSeekApi,
    private val discoverer: ModelDiscoverer,
) {

    data class Outcome(val remote: Int, val added: Int, val updated: Int)

    private val mutex = Mutex()

    fun isDeepSeek(provider: ProviderEntity): Boolean = DeepSeekSupport.isDeepSeek(provider.baseUrl)

    /** 应用启动自动同步与页面刷新可能并发；串行化避免 (provider_id, model_id) 唯一约束冲突。 */
    suspend fun sync(provider: ProviderEntity): Outcome = mutex.withLock {
        if (!isDeepSeek(provider)) return@withLock Outcome(0, 0, 0)
        val key = store.apiKeyFor(provider)
            ?: throw IllegalStateException("DeepSeek 供应商未配置 API Key")
        val remote = api.listModels(provider.baseUrl, key)
        if (remote.isEmpty()) return Outcome(0, 0, 0)

        val existing = store.observeModels(provider.id).first()
        val byModel = existing.associateBy { it.modelId }
        val now = System.currentTimeMillis()
        var added = 0
        var updated = 0
        for (info in remote) {
            val discovered = info.toDiscovered()
            val fresh = discoverer.capabilitiesFor(discovered)
            val old = byModel[info.id]
            if (old == null) {
                store.insertModels(
                    listOf(
                        ModelEntity(
                            id = UUID.randomUUID().toString(),
                            providerId = provider.id,
                            modelId = info.id,
                            displayName = info.name ?: info.id,
                            capabilitiesJson = ModelCapabilitiesJson.encode(fresh),
                            addedAt = now,
                        )
                    )
                )
                added++
            } else {
                val oldCaps = ModelCapabilitiesJson.decode(old.capabilitiesJson)
                val caps = if (oldCaps.source == CapabilitySource.USER_MANUAL) oldCaps else fresh
                val display = info.name ?: old.displayName
                if (caps != oldCaps || display != old.displayName) {
                    store.updateModel(
                        old.copy(
                            displayName = display,
                            capabilitiesJson = ModelCapabilitiesJson.encode(caps),
                        )
                    )
                    updated++
                }
            }
        }
        Outcome(remote.size, added, updated)
    }

    suspend fun balance(provider: ProviderEntity): DeepSeekApi.Balance {
        val key = store.apiKeyFor(provider)
            ?: throw IllegalStateException("DeepSeek 供应商未配置 API Key")
        return api.balance(provider.baseUrl, key)
    }

    private fun DeepSeekApi.ModelInfo.toDiscovered(): DiscoveredModel = DiscoveredModel(
        id = id,
        contextWindow = contextWindow,
        maxOutput = maxOutput,
        ownedBy = "deepseek",
        displayName = name,
        inputModalities = inputModalities,
        effortLevels = effortLevels,
        defaultEffort = defaultEffort,
        systemPromptUpdate = systemPromptUpdate,
    )
}

/** App 每个进程首次进入前台时同步 DeepSeek 模型；失败静默（屏幕内仍可手动刷新）。 */
@Singleton
class DeepSeekAutoSync @Inject constructor(
    private val store: ProvidersStore,
    private val syncService: DeepSeekSyncService,
) {
    suspend fun run() {
        val providers = store.observeProviders().first()
        for (provider in providers) {
            if (!syncService.isDeepSeek(provider)) continue
            if (store.apiKeyFor(provider).isNullOrBlank()) continue
            runCatching { syncService.sync(provider) }
        }
    }
}
