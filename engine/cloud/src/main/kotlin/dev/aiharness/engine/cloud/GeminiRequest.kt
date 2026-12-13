package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.ToolArguments
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.Base64

internal class GeminiRequest(
    request: GenerateRequest,
    options: CloudGenerationOptions,
    private val history: GeminiHistory,
) {
    val messages: List<ChatMessage> = withRequestImages(request.messages, request.imagePaths)
    private val model = request.model.removePrefix("models/").lowercase()

    val body = buildJsonObject {
        val system = messages.filter { it.role == Role.SYSTEM }.joinToString("\n\n") { it.content }
        if (system.isNotBlank()) putJsonObject("systemInstruction") {
            put("parts", JsonArray(listOf(textPart(system))))
        }
        put("contents", JsonArray(contents()))
        if (request.tools.isNotEmpty()) {
            put("tools", JsonArray(listOf(buildJsonObject {
                put("functionDeclarations", JsonArray(request.tools.map { tool ->
                    buildJsonObject {
                        put("name", tool.name)
                        put("description", tool.description)
                        put("parametersJsonSchema", ToolArguments.parseObject(tool.parametersJson))
                    }
                }))
            })))
        }
        val generation = buildJsonObject {
            putFinite("temperature", options.temperature)
            putFinite("topP", options.topP)
            options.topK?.let { put("topK", it) }
            putFinite("presencePenalty", options.presencePenalty)
            putFinite("frequencyPenalty", options.frequencyPenalty)
            options.seed?.let { put("seed", it) }
            options.outputLimit(request.sampling.maxTokens)?.let { put("maxOutputTokens", it) }
            if (request.sampling.stopSequences.isNotEmpty()) {
                put("stopSequences", JsonArray(request.sampling.stopSequences.map(::JsonPrimitive)))
            }
            thinkingConfig(request.thinkingLevel)?.let { put("thinkingConfig", it) }
        }
        if (generation.isNotEmpty()) put("generationConfig", generation)
    }

    private fun contents(): List<JsonObject> = buildList {
        val conversation = messages.filter { it.role != Role.SYSTEM }
        val activeUser = conversation.indexOfLast { it.role == Role.USER }
        var turnStart = 0
        var index = 0
        while (index < conversation.size) {
            val message = conversation[index]
            when (message.role) {
                Role.USER -> {
                    turnStart = index
                    add(content("user", messageParts(message).ifEmpty { listOf(textPart("")) }))
                    index++
                }
                Role.ASSISTANT -> {
                    val calls = message.toolCalls
                    val cached = history.find(conversation.subList(turnStart, index), message)
                    val parts = cached ?: buildList {
                        addAll(messageParts(message))
                        calls.forEachIndexed { callIndex, call ->
                            add(buildJsonObject {
                                putJsonObject("functionCall") {
                                    put("name", call.name)
                                    wireId(call.id)?.let { put("id", it) }
                                    put("args", ToolArguments.objectOrNull(call.argumentsJson) ?: buildJsonObject {})
                                }
                                // Google documents this marker for imported calls without signatures.
                                if (index > activeUser && callIndex == 0 && usesThinkingLevel()) {
                                    put("thoughtSignature", "skip_thought_signature_validator")
                                }
                            })
                        }
                    }
                    if (parts.isNotEmpty()) add(content("model", parts))
                    index++
                    if (calls.isEmpty()) continue

                    val results = linkedMapOf<String, ChatMessage>()
                    while (index < conversation.size && conversation[index].role == Role.TOOL) {
                        val result = conversation[index++]
                        result.toolCallId?.let { results.putIfAbsent(it, result) }
                    }
                    val originalCalls = cached?.mapNotNull { it["functionCall"] as? JsonObject }
                    add(content("user", calls.mapIndexed { callIndex, call ->
                        val original = originalCalls?.getOrNull(callIndex)
                        val id = if (original != null) original.string("id") else wireId(call.id)
                        functionResponse(call.name, id, results[call.id])
                    }))
                }
                Role.TOOL -> {
                    // A projected history can start after its matching assistant message was compacted.
                    if (message.content.isNotBlank()) {
                        add(content("user", listOf(textPart("工具结果：${message.content}"))))
                    }
                    index++
                }
                Role.SYSTEM -> error("System messages are filtered before building contents")
            }
        }
        require(isNotEmpty()) { "Gemini 请求缺少对话内容" }
    }

    private fun thinkingConfig(level: ThinkingLevel): JsonObject? {
        if (level == ThinkingLevel.DEFAULT) return null
        if (usesThinkingLevel()) {
            val minimal = model.startsWith("gemini-3-flash") || model.startsWith("gemini-3.1-flash") ||
                model.startsWith("gemini-3.5-flash") || model.startsWith("gemini-3.6-flash")
            val effort = when (level) {
                ThinkingLevel.OFF -> if (minimal) "MINIMAL" else "LOW"
                ThinkingLevel.LOW -> "LOW"
                ThinkingLevel.MEDIUM -> if (model.startsWith("gemini-3-pro")) "HIGH" else "MEDIUM"
                ThinkingLevel.VERY_HIGH, ThinkingLevel.MAX -> if (model.startsWith("gemini-4-neon") ||
                    model.startsWith("gemini-4-hydrogen")) "XHIGH" else "HIGH"
                else -> "HIGH"
            }
            return buildJsonObject {
                if (level != ThinkingLevel.OFF) put("includeThoughts", true)
                put("thinkingLevel", effort)
            }
        }
        if (!model.startsWith("gemini-2.5-") || "image" in model) return null
        val pro = model.startsWith("gemini-2.5-pro")
        if (!pro && !model.startsWith("gemini-2.5-flash")) return null
        if (level == ThinkingLevel.OFF && pro) return null
        return buildJsonObject {
            if (level != ThinkingLevel.OFF) put("includeThoughts", true)
            put("thinkingBudget", when (level) {
                ThinkingLevel.OFF -> 0
                ThinkingLevel.LOW -> 512
                ThinkingLevel.MEDIUM -> 2_048
                ThinkingLevel.HIGH -> 8_192
                ThinkingLevel.VERY_HIGH -> 16_384
                else -> if (pro) 32_768 else 24_576
            })
        }
    }

    private fun usesThinkingLevel(): Boolean = model.startsWith("gemini-3") || model.startsWith("gemini-4")

    private fun functionResponse(name: String, id: String?, result: ChatMessage?): JsonObject = buildJsonObject {
        putJsonObject("functionResponse") {
            put("name", name)
            id?.let { put("id", it) }
            val output = result?.content ?: "工具结果缺失（会话历史不完整）"
            // Tool results are text by contract. Preserve structured objects and arrays when supplied.
            val parsed = runCatching { Json.parseToJsonElement(output) }.getOrNull()
            putJsonObject("response") {
                put(if (result == null || result.toolResultIsError) "error" else "output", parsed?.strictToolOutput() ?: JsonPrimitive(output))
            }
        }
    }

    private fun JsonElement.strictToolOutput(): JsonElement? = when (this) {
        is JsonObject -> takeIf { values.all { it.isStrictJson() } }
        is JsonArray -> takeIf { all { it.isStrictJson() } }
        else -> null
    }

    private fun JsonElement.isStrictJson(): Boolean = when (this) {
        is JsonObject -> values.all { it.isStrictJson() }
        is JsonArray -> all { it.isStrictJson() }
        is JsonPrimitive -> isString || content in JSON_LITERALS || JSON_NUMBER.matches(content)
    }

    private fun messageParts(message: ChatMessage): List<JsonObject> = buildList {
        if (message.content.isNotEmpty()) add(textPart(message.content))
        val paths = message.imagePaths.toMutableSet()
        for (path in paths) add(inlineImage(path))
        // ChatMedia is presentation-only on assistant history. User attachments can also carry videos.
        if (message.role == Role.USER) {
            for (media in message.media) {
                if (!paths.add(media.path)) continue
                if (media.mimeType.startsWith("image/")) add(inlineImage(media.path))
                else if (media.mimeType in VIDEO_TYPES) {
                    val bytes = readMedia(media.path, MAX_VIDEO_BYTES)
                    add(inlineData(media.mimeType, Base64.getEncoder().encodeToString(bytes)))
                }
            }
        }
    }

    private fun inlineImage(path: String): JsonObject {
        val bytes = if (path.startsWith("data:")) {
            val comma = path.indexOf(',')
            require(comma > 0 && path.substring(0, comma).startsWith("data:image/") &&
                path.substring(0, comma).endsWith(";base64")) { "Gemini 图片 data URL 无效" }
            require(path.length - comma - 1 <= 4 * ((ImageEncoder.MAX_BYTES + 2) / 3)) { "Gemini 图片超过大小上限" }
            Base64.getDecoder().decode(path.substring(comma + 1))
        } else readMedia(path, ImageEncoder.MAX_BYTES)
        val image = ImageEncoder.encode(bytes)
        return inlineData(image.mediaType, image.base64)
    }

    private fun inlineData(mimeType: String, data: String): JsonObject = buildJsonObject {
        putJsonObject("inlineData") {
            put("mimeType", mimeType)
            put("data", data)
        }
    }

    private fun readMedia(path: String, maxBytes: Int): ByteArray {
        val file = File(path)
        require(file.isFile && file.length() in 1L..maxBytes.toLong()) { "Gemini 本地媒体缺失或超过大小上限" }
        val bytes = file.inputStream().buffered().use { input ->
            // Bound the read even if a file is replaced after the size check.
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(count <= maxBytes - output.size()) { "Gemini 本地媒体超过大小上限" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        require(bytes.isNotEmpty()) { "Gemini 本地媒体为空" }
        return bytes
    }

    private companion object {
        const val MAX_VIDEO_BYTES = 14 * 1024 * 1024
        val JSON_LITERALS = setOf("null", "true", "false")
        val JSON_NUMBER = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
        val VIDEO_TYPES = setOf("video/mp4", "video/webm", "video/quicktime", "video/3gpp", "video/mpeg",
            "video/avi", "video/x-flv", "video/mpg", "video/wmv")

        fun JsonObjectBuilder.putFinite(name: String, value: Float?) {
            if (value == null) return
            require(value.isFinite())
            put(name, value)
        }

        fun wireId(id: String): String? = id.takeIf { it.isNotBlank() && !it.startsWith(GEMINI_LOCAL_CALL_PREFIX) }

        fun withRequestImages(messages: List<ChatMessage>, images: List<String>): List<ChatMessage> {
            if (images.isEmpty()) return messages
            val index = messages.indexOfLast { it.role == Role.USER }
            require(index >= 0) { "Gemini 图片需要用户消息" }
            return messages.toMutableList().apply {
                this[index] = this[index].copy(imagePaths = (this[index].imagePaths + images).distinct())
            }
        }

        fun content(role: String, parts: List<JsonObject>): JsonObject = buildJsonObject {
            put("role", role)
            put("parts", JsonArray(parts))
        }

        fun textPart(text: String): JsonObject = buildJsonObject { put("text", text) }
    }
}

internal const val GEMINI_LOCAL_CALL_PREFIX = "gemini-local-"

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
