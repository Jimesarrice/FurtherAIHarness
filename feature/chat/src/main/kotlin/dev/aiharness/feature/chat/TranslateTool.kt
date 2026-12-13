package dev.aiharness.feature.chat

import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal const val TRANSLATE = "translate"

internal data class TranslationInput(val text: String, val targetLang: String, val sourceLang: String?, val offline: Boolean)

internal fun interface Translator {
    suspend fun translate(input: TranslationInput, sources: Set<LocalContentSource>): String?
}

/** Host-provided provenance can only strengthen the route. There is no fallback on a local failure. */
internal class RoutingTranslator(
    private val current: suspend (TranslationInput) -> String?,
    private val local: suspend (TranslationInput) -> String?,
    private val offline: suspend (TranslationInput) -> String? = { null },
) : Translator {
    override suspend fun translate(input: TranslationInput, sources: Set<LocalContentSource>): String? = when {
        sources.isNotEmpty() -> local(input)
        input.offline -> offline(input)
        else -> current(input)
    }
}

internal class TranslateTool(
    private val translator: Translator,
    private val turnSources: Set<LocalContentSource> = emptySet(),
    private val currentOnDevice: Boolean = false,
) {
    val definition = s8ToolDefinition(ToolDefinition(
        ToolSchema(TRANSLATE, "翻译文本，默认使用当前模型；敏感内容必须标记 sensitive=true，只走端侧对话模型。offline=true 可选 ML Kit（需明确 source_lang 和谷歌服务）。",
            """{"type":"object","properties":{"text":{"type":"string","maxLength":8000},"target_lang":{"type":"string"},"source_lang":{"type":"string"},"sensitive":{"type":"boolean","default":false},"offline":{"type":"boolean","default":false}},"required":["text","target_lang"],"additionalProperties":false}"""),
        isReadOnly = true,
        executor = ToolExecutor(::run),
    ))

    private suspend fun run(raw: String): ToolResult {
        val args = ToolArguments.objectOrNull(raw) ?: return error("翻译参数无效")
        if (!keys.containsAll(args.keys)) return error("翻译参数无效")
        fun string(name: String) = (args[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        fun flag(name: String) = if (name !in args) false else
            (args[name] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        val text = string("text")?.takeIf(String::isNotBlank) ?: return error("缺少 text")
        if (text.length > 8000) return error("text 超过 8000 字符，请分段翻译")
        val target = string("target_lang")?.takeIf(language::matches) ?: return error("target_lang 无效，请使用语言代码，例如 zh-CN")
        val source = string("source_lang")?.takeIf(language::matches)
        if ("source_lang" in args && source == null) return error("source_lang 无效")
        val sensitive = flag("sensitive") ?: return error("sensitive 必须为布尔值")
        val offline = flag("offline") ?: return error("offline 必须为布尔值")
        // Ordinary attachment provenance goes through the current model's real outbound gate.
        // Explicitly sensitive text and protected sources never fall back to the cloud.
        val scope = OutboundPrivacy.active()
        val provenance = turnSources + scope?.sources.orEmpty()
        val ordinaryAttachment = !sensitive && scope != null && scope.sources.containsAll(turnSources) &&
            provenance.all { it == LocalContentSource.DOCUMENT || it == LocalContentSource.MEDIA || it == LocalContentSource.FILE_PATH }
        val sources = when {
            ordinaryAttachment -> emptySet()
            sensitive && provenance.isEmpty() -> setOf(LocalContentSource.SENSITIVE_TEXT)
            else -> provenance
        }
        if (sources.isEmpty() && offline && source == null) return error("ML Kit 离线翻译需要 source_lang")
        val translated = try {
            translator.translate(TranslationInput(text, target, source, offline), sources)?.takeIf(String::isNotBlank)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutboundPrivacyDenied) {
            throw e
        } catch (_: Exception) {
            null // Provider errors must not echo text or credentials into the transcript.
        } ?: return when {
            sources.isNotEmpty() -> {
                val message = "端侧模型不可用或翻译失败；请安装或切换到可用的端侧对话模型。未回退到在线模型。"
                ToolResult(message, isError = true, localSources = sources, awaitUser = true,
                    terminalMessage = message.takeUnless { currentOnDevice })
            }
            offline -> error("ML Kit 离线翻译不可用：请检查谷歌服务、语言支持及离线语言包。未回退到在线模型。")
            else -> error("当前对话模型未完成翻译；请重试或分段。")
        }
        // For an online turn, show the tagged result in its tool card without a follow-up inference.
        // Its provenance stays in history and is subject to the existing cloud consent gate on later turns.
        return ToolResult(translated, awaitUser = sources.isNotEmpty(), localSources = provenance + sources,
            terminalMessage = if (sources.isNotEmpty() && !currentOnDevice) "敏感文本已在端侧翻译，请查看工具结果。未将翻译结果发给在线模型。" else null)
    }

    private fun error(message: String) = ToolResult(message, isError = true)

    private companion object {
        val keys = setOf("text", "target_lang", "source_lang", "sensitive", "offline")
        val language = Regex("[A-Za-z]{2,8}(?:-[A-Za-z0-9]{2,8}){0,3}")
    }
}
