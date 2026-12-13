package dev.aiharness.device

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.DeepSeekChatTools
import dev.aiharness.agent.DeepSeekToolBackend
import dev.aiharness.agent.DeepSeekTools
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import dev.aiharness.core.engine.OutboundRecipient
import dev.aiharness.core.engine.fingerprint
import dev.aiharness.engine.cloud.DeepSeekApi
import dev.aiharness.engine.cloud.DeepSeekSupport
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * DeepSeek Skill 的 App 实现：每次调用时解析「已配置 Key 的官方供应商」，
 * 不缓存密钥；没有可用供应商时给出可读错误，由模型看到并决定是否改用其他方式。
 */
@Singleton
class AppDeepSeekToolBackend @Inject constructor(
    private val providers: ProviderRepository,
    private val api: DeepSeekApi,
    private val quota: CloudParseQuota,
    @ApplicationContext context: Context,
    capabilities: CapabilityBroker,
) : DeepSeekToolBackend {

    private val fs = deviceToolFileSystem(context, capabilities)

    override suspend fun isAvailable(): Boolean = targetOrNull() != null

    override suspend fun search(query: String, count: Int, needContent: Boolean): String {
        val (provider, key) = target()
        OutboundPrivacy.check(recipient(provider, key), fingerprint(query, count.toString(), needContent.toString()))
        val results = api.search(provider.baseUrl, key, query, count, needContent)
        if (results.isEmpty()) return "未找到相关结果。"
        return results.mapIndexed { index, r ->
            buildString {
                append("[${index + 1}] ").append(r.title.ifBlank { "(无标题)" }).append('\n')
                append(r.url).append('\n')
                val meta = listOfNotNull(
                    r.siteName,
                    r.date,
                    r.rerankScore?.let { "评分 ${"%.2f".format(it)}" },
                    r.authority?.takeIf { it >= 0 }?.let { "权威 $it" },
                )
                if (meta.isNotEmpty()) append(meta.joinToString(" · ")).append('\n')
                append(r.summary.ifBlank { r.snippet })
                if (needContent && r.content.isNotBlank()) append("\n正文：\n").append(r.content.take(6000))
            }
        }.joinToString("\n\n")
    }

    override suspend fun fetch(url: String): String {
        val (provider, key) = target()
        OutboundPrivacy.check(recipient(provider, key), fingerprint(url))
        val page = api.fetch(provider.baseUrl, key, url)
        return "# ${page.title.ifBlank { url }}\n\n${page.content.take(12000)}"
    }

    override suspend fun ocr(filePath: String, richLayout: Boolean): String {
        val file = DeepSeekFilePolicy.validate(fs.resolve(filePath).path)
        val purpose = DeepSeekFilePolicy.purposeForOcr(file.path, richLayout)
        val (provider, key) = target()
        OutboundPrivacy.check(recipient(provider, key), fingerprint(file.path, purpose), fileSources)
        quota.reserve(file.length())
        val result = api.ocr(provider.baseUrl, key, file, purpose)
        return buildString {
            append("OCR 完成：${result.pageCount} 页\n")
            result.pages.forEach { page ->
                append("\n--- 第 ${page.index + 1} 页 (${page.finishReason ?: "stop"}) ---\n")
                append(page.text.ifBlank { "(无文字)" })
            }
        }
    }

    override suspend fun analyzeFile(filePath: String, question: String, richLayout: Boolean): String =
        analyzeResolvedFile(fs.resolve(filePath), question, richLayout)

    /** For doc_parse: pass the resolved source or the extraction file created by DocumentParseRunner. */
    internal suspend fun analyzeResolvedFile(file: File, question: String, richLayout: Boolean = false): String {
        DeepSeekFilePolicy.validate(file.path)
        val purpose = DeepSeekFilePolicy.purposeForAnalyze(file.path, richLayout)
        val (provider, key) = target()
        val destination = recipient(provider, key)
        OutboundPrivacy.check(destination, fingerprint(file.path, purpose), fileSources)
        quota.reserve(file.length())
        val uploaded = api.uploadFile(provider.baseUrl, key, file, purpose)
        var cleaned = false
        val answer = try {
            try {
                OutboundPrivacy.check(destination, fingerprint(uploaded.id, question), fileSources)
                api.chatWithFile(provider.baseUrl, key, uploaded.id, question)
            } finally {
                withContext(NonCancellable) {
                    cleaned = runCatching { api.deleteFile(provider.baseUrl, key, uploaded.id) }.getOrDefault(false)
                }
            }
        } catch (_: OutboundPrivacyDenied) {
            val cleanup = if (cleaned) {
                "临时云文件已删除。"
            } else {
                "未确认临时云文件已删除。请用 deepseek_file_delete 删除 ${uploaded.id}。"
            }
            throw OutboundPrivacyDenied("文件已上传至 DeepSeek（${uploaded.id}），后续分析问题因隐私授权未通过而未发送。$cleanup")
        }
        return "文件 ${uploaded.filename}（${uploaded.id}）分析结果：\n$answer\n" +
            if (cleaned) "临时云文件已删除。" else "临时云文件清理失败，请用 deepseek_file_delete 删除 ${uploaded.id}。"
    }

    override suspend fun files(): String {
        val (provider, key) = target()
        val files = api.listFiles(provider.baseUrl, key)
        if (files.isEmpty()) return "当前 DeepSeek 账户没有已上传文件。"
        return files.joinToString("\n") { f ->
            "${f.id} | ${f.filename} | ${DeepSeekFilePolicy.formatSize(f.bytes)} | ${f.purpose}"
        }
    }

    override suspend fun deleteFile(fileId: String): String {
        val (provider, key) = target()
        OutboundPrivacy.check(recipient(provider, key), fingerprint("deleteFile", fileId), setOf(LocalContentSource.CLOUD_FILES))
        return if (api.deleteFile(provider.baseUrl, key, fileId)) {
            "已删除 $fileId"
        } else {
            "删除失败：$fileId"
        }
    }

    override suspend fun balance(): String {
        val (provider, key) = target()
        val b = api.balance(provider.baseUrl, key)
        return buildString {
            append("可用：").append(if (b.available) "是" else "否").append('\n')
            append("币种：").append(b.currency ?: "-").append('\n')
            append("总额：").append(b.total ?: "-").append('\n')
            append("赠金：").append(b.granted ?: "-").append('\n')
            append("充值：").append(b.toppedUp ?: "-")
        }
    }

    override suspend fun models(): String {
        val (provider, key) = target()
        val models = api.listModels(provider.baseUrl, key)
        if (models.isEmpty()) return "DeepSeek 未返回可用模型。"
        return models.joinToString("\n\n") { m ->
            buildString {
                append(m.id).append(" · ").append(m.name ?: m.id).append('\n')
                append("上下文：").append(m.contextWindow ?: -1).append(" tokens；输出上限：").append(m.maxOutput ?: -1)
                append('\n')
                append("输入模态：").append(m.inputModalities.joinToString(",").ifBlank { "text" })
                append("；推理档位：").append(m.effortLevels.joinToString(",").ifBlank { "-" })
            }
        }
    }

    private val fileSources = setOf(LocalContentSource.DOCUMENT, LocalContentSource.FILE_PATH)
    private fun recipient(provider: ProviderEntity, key: String) =
        OutboundRecipient.endpoint("DeepSeek", provider.baseUrl, provider.id, key)

    private suspend fun target(): Pair<ProviderEntity, String> {
        val provider = targetOrNull()
            ?: throw CloudProviderUnavailable("未配置可用的 DeepSeek 官方供应商（Base URL 需为 api.deepseek.com 且已填 API Key）；未上传")
        val key = providers.apiKeyFor(provider)
            ?: throw CloudProviderUnavailable("DeepSeek 供应商未配置 API Key；未上传")
        return provider to key
    }

    private suspend fun targetOrNull(): ProviderEntity? {
        val all = providers.observeProviders().first()
        for (provider in all) {
            if (!DeepSeekSupport.isDeepSeek(provider.baseUrl)) continue
            val key = providers.apiKeyFor(provider) ?: continue
            if (key.isNotBlank()) return provider
        }
        return null
    }
}

/** 把 backend 收成聊天层可注入的 Skill 提供者。 */
@Singleton
class AppDeepSeekChatTools @Inject constructor(
    private val backend: AppDeepSeekToolBackend,
) : DeepSeekChatTools {
    override suspend fun isAvailable(): Boolean = backend.isAvailable()
    override fun definitions(): List<ToolDefinition> = DeepSeekTools.definitions(backend)
}
