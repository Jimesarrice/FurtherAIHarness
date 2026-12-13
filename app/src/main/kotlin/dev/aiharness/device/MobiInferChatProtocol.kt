package dev.aiharness.device

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.TokenUsage
import dev.aiharness.core.engine.ToolArguments
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

internal object MobiInferChatProtocol {
    fun encode(request: GenerateRequest): ByteArray {
        val messages = request.messages
        require(messages.lastOrNull()?.role in setOf(Role.USER, Role.TOOL) && request.imagePaths.isEmpty() &&
            messages.all { it.role == Role.TOOL || (it.imagePaths.isEmpty() && it.media.isEmpty()) }) {
            "Qwen4 的聊天输入支持文本，最后一条消息须为用户输入或工具结果。"
        }
        val tools = request.tools.map { schema ->
            function(buildJsonObject {
                put("name", schema.name)
                put("description", schema.description)
                put("parameters", ToolArguments.parseObject(schema.parametersJson))
            })
        }
        return buildJsonObject {
            put("messages", JsonArray(orderedMessages(messages).map(::message)))
            put("tools", JsonArray(tools))
        }.toString().encodeToByteArray()
    }

    /** Parallel tool results can reach the session log in completion order. */
    private fun orderedMessages(messages: List<ChatMessage>): List<ChatMessage> = buildList {
        val pending = linkedMapOf<String, ChatMessage?>()
        for (message in messages) {
            if (message.role == Role.TOOL) {
                val id = message.toolCallId
                require(id in pending && pending[id] == null) { "Qwen4 工具结果缺少对应调用。" }
                pending[checkNotNull(id)] = message
                if (pending.values.none { it == null }) {
                    addAll(pending.values.filterNotNull())
                    pending.clear()
                }
            } else {
                require(pending.isEmpty()) { "Qwen4 工具调用缺少结果。" }
                add(message)
                for (call in message.toolCalls) {
                    require(call.id.isNotBlank() && call.id !in pending) { "Qwen4 工具调用标识无效。" }
                    pending[call.id] = null
                }
            }
        }
        require(pending.isEmpty()) { "Qwen4 工具调用缺少结果。" }
    }

    private fun message(message: ChatMessage): JsonObject = buildJsonObject {
        put("role", message.role.name.lowercase())
        val content = if (message.role == Role.TOOL && message.toolResultIsError) {
            "[工具未成功]\n${message.content}"
        } else message.content
        put("content", content)
        message.toolCallId?.let { put("tool_call_id", it) }
        if (message.toolCalls.isNotEmpty()) {
            put("tool_calls", JsonArray(message.toolCalls.map { call ->
                function(buildJsonObject {
                    put("name", call.name)
                    put("arguments", ToolArguments.forHistory(call.argumentsJson))
                }, call.id)
            }))
        }
    }

    private fun function(fields: JsonObject, id: String? = null) = buildJsonObject {
        id?.let { put("id", it) }
        put("type", "function")
        put("function", fields)
    }
}

/** Model text and structured native events use separate channels. Calls are committed only on DONE. */
internal class MobiInferChatStream(private val offeredTools: Set<String>) {
    private val text = StringBuilder()
    private val calls = mutableListOf<ContentBlock.ToolCall>()
    private val callPrefix = "mobi_${UUID.randomUUID()}"

    fun onEvent(bytes: ByteArray): List<StreamChunk> = buildList {
        val event = Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject ?: error("Qwen4 事件无效。")
        event.string("reasoning")?.takeIf(String::isNotEmpty)?.let { add(StreamChunk.ReasoningDelta(0, it)) }
        event.string("text")?.takeIf(String::isNotEmpty)?.let {
            text.append(it)
            add(StreamChunk.TextDelta(0, it))
        }
        event["tool_calls"]?.let { batch ->
            check(batch is JsonArray && calls.isEmpty()) { "Qwen4 工具调用批次无效。" }
            batch.forEach { value ->
                val call = value as? JsonObject ?: error("Qwen4 工具调用无效。")
                val name = call.string("name")
                check(name != null && name in offeredTools) { "Qwen4 返回了本轮未启用的工具。" }
                val raw = call.string("arguments")
                val arguments = raw?.takeIf(String::isNotBlank)?.let(ToolArguments::objectOrNull)
                check(arguments != null && raw?.trim() != "null") { "Qwen4 工具参数无效。" }
                calls.add(ContentBlock.ToolCall("${callPrefix}_${calls.size}", name, arguments.toString()))
            }
        }
    }

    fun finish(limited: Boolean, input: Int, output: Int): List<StreamChunk> = buildList {
        add(StreamChunk.BlockEnd(0, ContentBlock.Text(text.toString())))
        if (!limited) calls.forEachIndexed { index, call ->
            val block = index + 1
            add(StreamChunk.BlockStart(block, BlockType.TOOL_CALL))
            add(StreamChunk.ToolCallDelta(block, call.id, call.name, call.argumentsJson))
            add(StreamChunk.BlockEnd(block, call))
        }
        add(StreamChunk.Usage(TokenUsage(input, output)))
        add(StreamChunk.Finish(when {
            limited -> FinishReason.LENGTH
            calls.isNotEmpty() -> FinishReason.TOOL_CALLS
            else -> FinishReason.STOP
        }))
    }

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
