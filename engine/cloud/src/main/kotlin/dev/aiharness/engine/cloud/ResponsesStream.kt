package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.StreamChunk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okio.BufferedSource

/** Only route-level rejection permits a second generation POST. */
internal object ResponsesCompatibility {
    private val routeCodes = setOf("unsupported_endpoint", "endpoint_not_supported", "unknown_endpoint", "route_not_found")
    private val genericCodes = setOf("invalid_request_error", "not_found", "method_not_allowed", "not_implemented")
    private val unsupportedRoute = Regex(
        "(?:the )?(?:responses(?: api| endpoint)?|(?:this )?endpoint|/responses) " +
            "(?:(?:is|are) )?(?:not supported|unsupported|not implemented|not found)[.!]?",
    )
    private val unknownRoute = Regex(
        "(?:cannot post|unknown endpoint|unrecognized request url):? (?:post )?/(?:[a-z0-9_.-]+/)*responses[.!]?",
    )

    fun allowsFallback(status: Int, raw: String, json: Json): Boolean {
        if (status !in setOf(400, 404, 405, 422, 501)) return false
        val parsed = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        val error = parsed?.obj("error") ?: parsed
        if (!canBeRouteError(error, status)) return false
        val message = (error.str("message") ?: error.str("detail") ?: raw).trim().lowercase()
        return namesUnsupportedRoute(error, message) || when (status) {
            404 -> message in setOf("", "not found", "404 page not found", "404 not found")
            405 -> message in setOf("", "method not allowed", "405 method not allowed")
            501 -> message in setOf("", "not implemented", "501 not implemented")
            else -> false
        }
    }

    fun explicitlyUnsupported(error: JsonObject?): Boolean =
        canBeRouteError(error) && namesUnsupportedRoute(error, error.str("message") ?: error.str("detail").orEmpty())

    private fun namesUnsupportedRoute(error: JsonObject?, message: String): Boolean {
        if (error.str("code")?.lowercase() in routeCodes || error.str("type")?.lowercase() in routeCodes) return true
        val text = message.trim().lowercase()
        return unsupportedRoute.matches(text) || unknownRoute.matches(text)
    }

    // A missing model, rejected parameter, or operational error is not a missing route,
    // even when its outer HTTP status or message resembles a compatibility error.
    private fun canBeRouteError(error: JsonObject?, status: Int? = null): Boolean =
        error.str("param").isNullOrBlank() && listOf(error.str("code"), error.str("type")).all { field ->
            val value = field?.lowercase()
            value.isNullOrBlank() || value in routeCodes || value in genericCodes || value == "error" || value == status?.toString()
        }
}

internal sealed interface ResponsesOutcome {
    data class Unsupported(val message: String) : ResponsesOutcome
    data class Failed(val message: String) : ResponsesOutcome
    data class Finished(val reason: FinishReason, val output: JsonArray? = null, val callIds: List<String> = emptyList()) : ResponsesOutcome
}

internal class ResponsesStream(private val json: Json, private val emit: (StreamChunk) -> Unit) {
    private data class Part(val output: Int, val content: Int, val type: BlockType, val channel: String)
    private class Block(val index: Int, val type: BlockType, val id: String? = null, val name: String? = null) {
        val value = StringBuilder()
    }

    private var nextIndex = 0
    private val parts = linkedMapOf<Part, Block>()
    private val tools = linkedMapOf<Int, Block>()
    private var accepted = false

    fun read(source: BufferedSource): ResponsesOutcome {
        var outcome: ResponsesOutcome? = null
        SseReader.forEachData(source) { payload ->
            if (payload == "[DONE]") return@forEachData false
            val event = json.parseToJsonElement(payload) as JsonObject
            val type = event.str("type").orEmpty()
            when (type) {
                "error", "response.failed" -> {
                    val error = event.obj("response")?.obj("error") ?: event.obj("error") ?: event
                    val message = error.str("message") ?: "Responses 生成失败"
                    outcome = if (!accepted && ResponsesCompatibility.explicitlyUnsupported(error)) {
                        ResponsesOutcome.Unsupported(message)
                    } else ResponsesOutcome.Failed(message)
                }
                "response.completed", "response.incomplete" -> {
                    val response = event.obj("response")
                    val reason = if (type == "response.incomplete") {
                        if (response?.obj("incomplete_details").str("reason") == "max_output_tokens") FinishReason.LENGTH
                        else null
                    } else FinishReason.STOP
                    response.arr("output").forEachIndexed { index, item -> applyItem(index, item as? JsonObject, allowNewTool = reason == FinishReason.STOP) }
                    closeBlocks(completeTools = reason == FinishReason.STOP)
                    response?.obj("usage")?.let { emit(StreamChunk.Usage(usage(it))) }
                    outcome = when {
                        reason == null -> ResponsesOutcome.Failed("Responses 输出未完成")
                        reason == FinishReason.STOP && tools.isNotEmpty() -> ResponsesOutcome.Finished(
                            FinishReason.TOOL_CALLS,
                            response?.get("output") as? JsonArray,
                            tools.toSortedMap().values.map { requireNotNull(it.id) },
                        )
                        else -> ResponsesOutcome.Finished(reason)
                    }
                }
                "response.output_item.added", "response.output_item.done" -> applyItem(event.output, event.obj("item"))
                "response.function_call_arguments.delta" -> toolDelta(event.output, event.str("delta").orEmpty())
                "response.function_call_arguments.done" -> tools[event.output]?.let { appendFinal(it, event.str("arguments")) }
                "response.output_text.delta", "response.output_text.done",
                "response.refusal.delta", "response.refusal.done",
                "response.reasoning_text.delta", "response.reasoning_text.done",
                "response.reasoning_summary_text.delta", "response.reasoning_summary_text.done" -> {
                    val channel = type.removePrefix("response.").substringBeforeLast('.')
                    val kind = if (channel.startsWith("reasoning_")) BlockType.REASONING else BlockType.TEXT
                    val index = if (channel == "reasoning_summary_text") event.num("summary_index") else event.num("content_index")
                    val part = Part(event.output, index, kind, channel)
                    if (type.endsWith(".delta")) event.str("delta")?.let { appendToPart(part, it, final = false) }
                    else event.str(if (channel == "refusal") "refusal" else "text")?.let { appendToPart(part, it, final = true) }
                }
            }
            // After any non-error data event, even from an unfamiliar dialect, do not assume
            // generation was rejected. SSE keep-alive comments never reach this callback.
            if (type != "error" && type != "response.failed") accepted = true
            outcome == null
        }
        if (outcome is ResponsesOutcome.Failed || outcome == null) closeBlocks(completeTools = false)
        return outcome ?: ResponsesOutcome.Failed("Responses SSE 流提前结束（无终止事件）")
    }

    private fun applyItem(output: Int, item: JsonObject?, allowNewTool: Boolean = true) {
        when (item.str("type")) {
            "function_call" -> if (allowNewTool) {
                val id = item.str("call_id")?.takeIf(String::isNotBlank) ?: return
                val name = item.str("name")?.takeIf(String::isNotBlank) ?: return
                val block = tools.getOrPut(output) {
                    start(BlockType.TOOL_CALL, id, name).also { emit(StreamChunk.ToolCallDelta(it.index, id, name, "")) }
                }
                appendFinal(block, item.str("arguments"))
            }
            "message" -> item.arr("content").forEachIndexed { index, value ->
                val content = value as? JsonObject
                when (content.str("type")) {
                    "output_text" -> content.str("text")?.let { appendToPart(Part(output, index, BlockType.TEXT, "output_text"), it, final = true) }
                    "refusal" -> content.str("refusal")?.let { appendToPart(Part(output, index, BlockType.TEXT, "refusal"), it, final = true) }
                }
            }
            "reasoning" -> {
                item.arr("summary").forEachIndexed { index, value ->
                    (value as? JsonObject).str("text")?.let { appendToPart(Part(output, index, BlockType.REASONING, "reasoning_summary_text"), it, final = true) }
                }
                item.arr("content").forEachIndexed { index, value ->
                    (value as? JsonObject).str("text")?.let { appendToPart(Part(output, index, BlockType.REASONING, "reasoning_text"), it, final = true) }
                }
            }
        }
    }

    private fun start(type: BlockType, id: String? = null, name: String? = null) =
        Block(nextIndex++, type, id, name).also { emit(StreamChunk.BlockStart(it.index, type)) }

    private fun appendToPart(part: Part, value: String, final: Boolean) {
        if (value.isEmpty()) return
        val block = parts.getOrPut(part) { start(part.type) }
        if (final) appendFinal(block, value) else append(block, value)
    }

    private fun toolDelta(output: Int, delta: String) {
        val tool = requireNotNull(tools[output]) { "Responses function arguments arrived without a call item" }
        append(tool, delta)
    }

    private fun appendFinal(block: Block, value: String?) {
        // Done events and the final response repeat the accumulated value. Never duplicate it.
        if (!value.isNullOrEmpty() && value.startsWith(block.value)) append(block, value.substring(block.value.length))
    }

    private fun append(block: Block, delta: String) {
        if (delta.isEmpty()) return
        block.value.append(delta)
        emit(when (block.type) {
            BlockType.TEXT -> StreamChunk.TextDelta(block.index, delta)
            BlockType.REASONING -> StreamChunk.ReasoningDelta(block.index, delta)
            BlockType.TOOL_CALL -> StreamChunk.ToolCallDelta(block.index, requireNotNull(block.id), null, delta)
        })
    }

    private fun closeBlocks(completeTools: Boolean) {
        for (block in parts.values) {
            val value = block.value.toString()
            val content = if (block.type == BlockType.TEXT) ContentBlock.Text(value) else ContentBlock.Reasoning(value)
            emit(StreamChunk.BlockEnd(block.index, content))
        }
        parts.clear()
        if (completeTools) for (block in tools.toSortedMap().values) {
            emit(StreamChunk.BlockEnd(block.index, ContentBlock.ToolCall(requireNotNull(block.id), requireNotNull(block.name), block.value.toString())))
        }
    }

    private fun usage(value: JsonObject) = OpenAiCompatAdapter.toTokenUsage(UsageDto(
        prompt_tokens = value.num("input_tokens"),
        completion_tokens = value.num("output_tokens"),
        prompt_tokens_details = value.obj("input_tokens_details")?.let { PromptTokensDetails(it.num("cached_tokens")) },
        completion_tokens_details = value.obj("output_tokens_details")?.let { CompletionTokensDetails(it.num("reasoning_tokens")) },
    ))
}

private val JsonObject.output get() = num("output_index")
private fun JsonObject?.str(key: String) = (this?.get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject?.num(key: String) = (this?.get(key) as? JsonPrimitive)?.intOrNull ?: 0
private fun JsonObject?.obj(key: String) = this?.get(key) as? JsonObject
private fun JsonObject?.arr(key: String) = (this?.get(key) as? JsonArray).orEmpty()
