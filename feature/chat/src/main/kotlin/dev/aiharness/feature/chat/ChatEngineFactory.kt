package dev.aiharness.feature.chat

import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.feature.providers.ProviderCompletionEngines

/** 引擎工厂接口：测试注入 fake，生产按供应商协议构造适配器。 */
interface ChatEngineFactory {
    fun create(
        provider: ProviderEntity,
        apiKey: String?,
        modelId: String? = null,
        contextLimit: Int? = null,
    ): CompletionEngine
}

class CloudChatEngineFactory(
    private val localModels: LocalChatModelSource? = null,
) : ChatEngineFactory {

    override fun create(
        provider: ProviderEntity,
        apiKey: String?,
        modelId: String?,
        contextLimit: Int?,
    ): CompletionEngine = when {
        provider.apiType == LocalChatModelSource.API_TYPE -> {
            val fileName = requireNotNull(modelId?.takeIf { it.isNotBlank() }) {
                "本机模型缺少文件名"
            }
            (localModels ?: error("本机模型引擎未配置"))
                .createEngine(fileName, contextLimit ?: 8192)
        }

        else -> ProviderCompletionEngines.create(provider, apiKey)
    }
}
