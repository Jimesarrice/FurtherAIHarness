package dev.aiharness.core.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** The shared argument format for model tool calls and their history. */
object ToolArguments {
    const val EMPTY = "{}"

    /** Some providers omit the argument delta entirely for parameterless calls. */
    fun normalize(raw: String?): String =
        if (raw.isNullOrBlank() || raw.trim() == "null") EMPTY else raw

    fun parseObject(raw: String?): JsonObject =
        Json.parseToJsonElement(normalize(raw)) as? JsonObject
            ?: throw IllegalArgumentException("工具参数必须是 JSON 对象")

    fun objectOrNull(raw: String?): JsonObject? = try {
        parseObject(raw)
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Rejected calls still have a matching result in history. Encode a valid input for the wire. */
    fun forHistory(raw: String?): String {
        val normalized = normalize(raw)
        return if (objectOrNull(normalized) != null) normalized else EMPTY
    }
}
