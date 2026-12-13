package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.TokenUsage
import dev.aiharness.core.engine.ToolCallRef
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import okio.BufferedSource
import java.util.UUID

internal class GeminiStream(private val emit: (StreamChunk) -> Unit) {
    private var blockIndex = 0
    private val text = StringBuilder()
    private val reasoning = StringBuilder()
    private val calls = mutableListOf<ContentBlock.ToolCall>()
    private val pending = mutableListOf<ContentBlock>()
    private var pendingChars = 0
    private val originalParts = mutableListOf<JsonObject>()
    private var originalChars = 0
    private var finishReason: String? = null
    private var failure: LlmFailure? = null
    private var usage: TokenUsage? = null
    private val usageCounts = mutableMapOf<String, Int>()

    data class Result(
        val finish: FinishReason,
        val failure: LlmFailure? = null,
        val assistant: ChatMessage? = null,
        val parts: List<JsonObject> = emptyList(),
        val trailingChunks: List<StreamChunk> = emptyList(),
    )

    fun read(source: BufferedSource, cancelled: () -> Boolean): Result {
        SseReader.forEachData(source) { payload ->
            if (cancelled() || payload.trim() == "[DONE]") return@forEachData false
            if (payload.isBlank()) return@forEachData true
            try {
                accept(Json.parseToJsonElement(payload) as? JsonObject ?: throw IllegalArgumentException())
            } catch (_: IllegalArgumentException) {
                failure = LlmFailure(LlmErrorCode.INFERENCE, "Gemini SSE 数据格式无效")
            }
            failure == null
        }
        if (cancelled()) return Result(FinishReason.CANCELLED)

        val finish = when (finishReason) {
            "STOP" -> if (calls.isEmpty()) FinishReason.STOP else FinishReason.TOOL_CALLS
            "MAX_TOKENS", "CONTINUATION" -> FinishReason.LENGTH
            else -> FinishReason.ERROR
        }
        if (failure == null && finish == FinishReason.ERROR) {
            failure = LlmFailure(LlmErrorCode.INFERENCE, when (finishReason) {
                null -> "Gemini SSE 流提前结束（缺少 finishReason）"
                "SAFETY", "IMAGE_SAFETY", "PROHIBITED_CONTENT", "IMAGE_PROHIBITED_CONTENT", "BLOCKLIST", "SPII" ->
                    "Gemini 响应被安全策略终止"
                "RECITATION", "IMAGE_RECITATION" -> "Gemini 响应因内容引用限制停止"
                "MISSING_THOUGHT_SIGNATURE" -> "Gemini 拒绝缺少思考签名的工具历史"
                "MALFORMED_FUNCTION_CALL", "UNEXPECTED_TOOL_CALL", "TOO_MANY_TOOL_CALLS" -> "Gemini 工具调用无效"
                else -> "Gemini 未能完成生成"
            })
        }
        val complete = failure == null && (finish == FinishReason.STOP || finish == FinishReason.TOOL_CALLS)
        val trailing = buildList {
            for (block in pending) {
                if (complete || block !is ContentBlock.ToolCall) emitBlock(block) { add(it) }
            }
            usage?.let { add(StreamChunk.Usage(it)) }
        }
        if (!complete) return Result(if (failure == null) finish else FinishReason.ERROR, failure, trailingChunks = trailing)
        return Result(finish, assistant = ChatMessage(
            role = Role.ASSISTANT,
            content = text.toString(),
            reasoning = reasoning.toString(),
            toolCalls = calls.map { ToolCallRef(it.id, it.name, it.argumentsJson) },
        ), parts = originalParts, trailingChunks = trailing)
    }

    private fun accept(event: JsonObject) {
        if ("error" in event) {
            failure = geminiFailure(error = event["error"] as? JsonObject)
            return
        }
        val feedback = event["promptFeedback"] as? JsonObject
        val blocked = feedback?.string("blockReason")
        if (!blocked.isNullOrBlank() && blocked != "BLOCK_REASON_UNSPECIFIED") {
            failure = LlmFailure(LlmErrorCode.INVALID_REQUEST, "Gemini 请求被安全策略拦截")
            return
        }
        (event["usageMetadata"] as? JsonObject)?.let(::recordUsage)
        val candidates = event.arrayOrNull("candidates") ?: return
        val candidate = candidates.asSequence().map { it as? JsonObject ?: throw IllegalArgumentException() }
            .firstOrNull { (it.count("index") ?: 0) == 0 } ?: return
        val content = candidate.objectOrNull("content")
        val parts = content?.arrayOrNull("parts")
        parts?.forEach { acceptPart(it as? JsonObject ?: throw IllegalArgumentException()) }
        val reason = candidate.string("finishReason")
        if (!reason.isNullOrBlank() && reason != "FINISH_REASON_UNSPECIFIED") finishReason = reason
    }

    private fun acceptPart(part: JsonObject) {
        val call = part.objectOrNull("functionCall")
        val partText = part.string("text")
        require("text" !in part || partText != null)
        val block = when {
            call != null -> {
                require("partialArgs" !in call && (call["willContinue"] as? JsonPrimitive)?.booleanOrNull != true)
                val name = requireNotNull(call.string("name")?.takeIf { it.isNotBlank() })
                val id = call.string("id")?.takeIf { it.isNotBlank() } ?: "$GEMINI_LOCAL_CALL_PREFIX${UUID.randomUUID()}"
                require(calls.none { it.id == id })
                val args = call["args"]?.let { it as? JsonObject ?: throw IllegalArgumentException() }
                ContentBlock.ToolCall(id, name, args?.toString() ?: "{}").also(calls::add)
            }
            partText.isNullOrEmpty() -> null
            (part["thought"] as? JsonPrimitive)?.booleanOrNull == true -> {
                reasoning.append(partText)
                ContentBlock.Reasoning(partText)
            }
            else -> {
                text.append(partText)
                ContentBlock.Text(partText)
            }
        }
        if (block != null) {
            // AgentLoop executes completed calls. Wait for STOP before exposing any call from this group.
            if (calls.isEmpty()) emitBlock(block) else {
                pendingChars += part.toString().length
                require(pendingChars <= GeminiHistory.MAX_PARTS_CHARS)
                pending.add(block)
            }
        }
        if (originalChars <= GeminiHistory.MAX_PARTS_CHARS) {
            originalChars += part.toString().length
            if (originalChars > GeminiHistory.MAX_PARTS_CHARS) originalParts.clear()
            else originalParts.add(part)
        }
    }

    private fun emitBlock(block: ContentBlock, emit: (StreamChunk) -> Unit = this.emit) {
        val index = blockIndex++
        emit(StreamChunk.BlockStart(index, block.type))
        emit(when (block) {
            is ContentBlock.Text -> StreamChunk.TextDelta(index, block.text)
            is ContentBlock.Reasoning -> StreamChunk.ReasoningDelta(index, block.text)
            is ContentBlock.ToolCall -> StreamChunk.ToolCallDelta(index, block.id, block.name, block.argumentsJson)
        })
        emit(StreamChunk.BlockEnd(index, block))
    }

    private fun recordUsage(metadata: JsonObject) {
        for (field in USAGE_FIELDS) metadata.count(field)?.let { usageCounts[field] = it.coerceAtLeast(0) }
        val prompt = usageCounts["promptTokenCount"] ?: 0
        val cache = usageCounts["cachedContentTokenCount"] ?: 0
        val toolInput = usageCounts["toolUsePromptTokenCount"] ?: 0
        usage = TokenUsage(
            inputTokens = ((prompt - cache).coerceAtLeast(0).toLong() + toolInput).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            outputTokens = usageCounts["candidatesTokenCount"] ?: 0,
            reasoningTokens = usageCounts["thoughtsTokenCount"] ?: 0,
            cacheReadTokens = cache,
            cacheMetricsAvailable = "cachedContentTokenCount" in usageCounts,
        )
    }

    private fun JsonObject.objectOrNull(key: String): JsonObject? = get(key)?.let {
        it as? JsonObject ?: throw IllegalArgumentException()
    }

    private fun JsonObject.arrayOrNull(key: String): JsonArray? = get(key)?.let {
        it as? JsonArray ?: throw IllegalArgumentException()
    }

    private companion object {
        val USAGE_FIELDS = listOf("promptTokenCount", "cachedContentTokenCount", "toolUsePromptTokenCount",
            "candidatesTokenCount", "thoughtsTokenCount")
    }
}

internal fun JsonObject.count(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

/** Only machine-readable status crosses the boundary. Gateway messages can echo headers or prompt data. */
internal fun geminiFailure(httpStatus: Int? = null, error: JsonObject? = null): LlmFailure {
    val rawStatus = httpStatus ?: error?.count("code")
    val status = error?.string("status")
    val invalidKey = (error?.get("details") as? JsonArray).orEmpty().any {
        (it as? JsonObject)?.string("reason") in setOf("API_KEY_INVALID", "API_KEY_EXPIRED", "API_KEY_SERVICE_BLOCKED")
    }
    val code = when {
        invalidKey || rawStatus in setOf(401, 403) || status in setOf("UNAUTHENTICATED", "PERMISSION_DENIED") -> LlmErrorCode.AUTH
        rawStatus == 429 || status == "RESOURCE_EXHAUSTED" -> LlmErrorCode.RATE_LIMIT
        rawStatus == 404 || status == "NOT_FOUND" -> LlmErrorCode.MODEL_NOT_FOUND
        rawStatus in setOf(400, 412, 422) || status in setOf("INVALID_ARGUMENT", "FAILED_PRECONDITION") -> LlmErrorCode.INVALID_REQUEST
        (rawStatus != null && rawStatus in 500..599) || status in setOf("INTERNAL", "UNAVAILABLE", "DEADLINE_EXCEEDED") -> LlmErrorCode.SERVER
        else -> LlmErrorCode.INFERENCE
    }
    val message = when (code) {
        LlmErrorCode.AUTH -> "Gemini 认证或访问权限失败"
        LlmErrorCode.RATE_LIMIT -> "Gemini 请求达到配额或速率上限"
        LlmErrorCode.MODEL_NOT_FOUND -> "Gemini 模型或端点不存在"
        LlmErrorCode.INVALID_REQUEST -> "Gemini 拒绝了请求参数或历史"
        LlmErrorCode.SERVER -> "Gemini 服务暂时不可用"
        else -> "Gemini 请求失败"
    }
    return LlmFailure(code, if (rawStatus == null) message else "$message ($rawStatus)", rawStatus)
}
