package dev.aiharness.feature.workspace

import dev.aiharness.core.data.db.ModelDao
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.feature.providers.ProviderCompletionEngines
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/** 文档 AI 的可替换接口；测试注入 fake，生产用第一个启用模型。 */
fun interface DocumentAiRunner {
    suspend fun generate(prompt: String): String
}

/**
 * 生产实现：取第一个启用模型 + 对应供应商密钥，流式生成后聚合文本。
 * 不持有明文密钥；密钥经取钥 lambda 注入适配器。
 */
class CloudDocumentAiRunner @Inject constructor(
    private val providers: ProviderRepository,
    private val modelDao: ModelDao,
) : DocumentAiRunner {

    override suspend fun generate(prompt: String): String {
        val model = modelDao.observeEnabled().first().firstOrNull()
            ?: error("没有启用模型，请先在供应商页添加并启用模型")
        val provider = providers.byId(model.providerId)
            ?: error("模型对应的供应商不存在")
        val engine = ProviderCompletionEngines.create(provider, providers.apiKeyFor(provider))
        val request = GenerateRequest(
            model = model.modelId,
            messages = listOf(
                ChatMessage(
                    Role.SYSTEM,
                    "你是文档写作助手。默认输出Markdown正文，保留标题层级、列表、表格、引用和代码等结构；用于本地预览及Word/PDF排版导出。不要解释过程，不要用包裹全文的代码围栏。",
                ),
                ChatMessage(Role.USER, prompt),
            ),
            sampling = SamplingParams(maxTokens = 0),
            thinkingLevel = ThinkingLevel.OFF,
            contextLimit = 8192,
        )
        val text = StringBuilder()
        var failure: String? = null
        engine.stream(request).collect { chunk ->
            when (chunk) {
                is StreamChunk.TextDelta -> text.append(chunk.text)
                is StreamChunk.Error -> failure = chunk.failure.message
                is StreamChunk.Finish -> if (chunk.reason == FinishReason.LENGTH) {
                    failure = "输出达到模型上限，未返回完整文档；原文保留，请缩小处理范围后重试"
                }
                else -> Unit
            }
        }
        failure?.let { error("文档 AI 失败：$it") }
        return text.toString().takeIf { it.isNotBlank() }
            ?: error("文档 AI 没有返回内容")
    }
}
