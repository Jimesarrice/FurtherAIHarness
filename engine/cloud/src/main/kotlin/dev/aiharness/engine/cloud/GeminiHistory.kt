package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.ToolArguments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.ByteString.Companion.encodeUtf8

/** The shared engine types have no slot for provider-specific parts. Keep them out of visible history. */
internal class GeminiHistory(endpoint: String, model: String, session: String, apiKey: String?) {
    private val scope = digest(JsonArray(listOf(endpoint, model, session, apiKey.orEmpty()).map(::JsonPrimitive)))

    fun find(turn: List<ChatMessage>, assistant: ChatMessage): List<JsonObject>? {
        if (assistant.imagePaths.isNotEmpty() || assistant.media.isNotEmpty()) return null
        return read(key(turn, assistant))
    }

    fun remember(messages: List<ChatMessage>, assistant: ChatMessage, parts: List<JsonObject>) {
        if (parts.none { "thoughtSignature" in it || "functionCall" in it }) return
        val history = messages.filter { it.role != Role.SYSTEM }
        val start = history.indexOfLast { it.role == Role.USER }.coerceAtLeast(0)
        store(key(history.subList(start, history.size), assistant), parts)
    }

    private fun key(turn: List<ChatMessage>, assistant: ChatMessage): String = scope + digest(JsonArray(
        (turn + assistant).map { message ->
            buildJsonObject {
                put("role", message.role.name)
                put("text", message.content)
                put("reasoning", message.reasoning)
                put("images", JsonArray(message.imagePaths.map(::JsonPrimitive)))
                put("media", JsonArray(message.media.map { media ->
                    JsonArray(listOf(JsonPrimitive(media.path), JsonPrimitive(media.mimeType)))
                }))
                message.toolCallId?.let { put("toolCallId", it) }
                put("toolResultIsError", message.toolResultIsError)
                put("calls", JsonArray(message.toolCalls.map { call ->
                    buildJsonObject {
                        put("id", call.id)
                        put("name", call.name)
                        put("args", ToolArguments.forHistory(call.argumentsJson))
                    }
                }))
            }
        },
    ))

    companion object {
        // Shared because the chat factory creates a new adapter for each user turn.
        private const val MAX_ENTRIES = 256
        internal const val MAX_PARTS_CHARS = 512 * 1024
        private const val MAX_CACHE_CHARS = 4 * 1024 * 1024
        private data class Entry(val parts: List<JsonObject>, val chars: Int)
        private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
        private var chars = 0

        @Synchronized
        private fun read(key: String): List<JsonObject>? = entries[key]?.parts

        @Synchronized
        private fun store(key: String, parts: List<JsonObject>) {
            val size = parts.sumOf { it.toString().length }
            if (size > MAX_PARTS_CHARS) return
            val old = entries.put(key, Entry(parts.toList(), size))
            chars += size - (old?.chars ?: 0)
            val iterator = entries.entries.iterator()
            while (entries.size > MAX_ENTRIES || chars > MAX_CACHE_CHARS) {
                chars -= iterator.next().value.chars
                iterator.remove()
            }
        }

        private fun digest(value: JsonArray): String = value.toString().encodeUtf8().sha256().hex()
    }
}
