package dev.aiharness.core.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 能力档案的 JSON 编解码（Room `models.capabilities_json` 的唯一格式）。
 *
 * 手写 JsonObject 而不是序列化注解：ModelCapabilities 是领域契约，
 * 不想让序列化注解污染契约类型；同时要求对脏数据/未知枚举做保守回落，
 * 而不是让整条模型记录因一个未知字段解码失败。
 */
object ModelCapabilitiesJson {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun encode(capabilities: ModelCapabilities): String = buildJsonObject {
        capabilities.contextWindow?.let { put("contextWindow", it) }
        capabilities.maxOutput?.let { put("maxOutput", it) }
        put("vision", capabilities.vision)
        put("audioIn", capabilities.audioIn)
        put("fileIn", capabilities.fileIn)
        put("tools", capabilities.tools)
        put("thinking", buildJsonObject {
            put("form", capabilities.thinking.form.name)
            put("levels", buildJsonArray {
                capabilities.thinking.levels.forEach { add(it.name) }
            })
            capabilities.thinking.budgetMinTokens?.let { put("budgetMinTokens", it) }
            capabilities.thinking.budgetMaxTokens?.let { put("budgetMaxTokens", it) }
            put("defaultLevel", capabilities.thinking.defaultLevel.name)
        })
        put("source", capabilities.source.name)
    }.toString()

    /** 空串/非法 JSON/未知字段一律回落默认档案，绝不抛异常（旧库前向兼容）。 */
    fun decode(text: String?): ModelCapabilities {
        if (text.isNullOrBlank()) return ModelCapabilities()
        val root = runCatching { json.parseToJsonElement(text).asObjectOrNull() }
            .getOrNull() ?: return ModelCapabilities()

        val thinking = root["thinking"].asObjectOrNull()
        return ModelCapabilities(
            contextWindow = root.longOrNull("contextWindow"),
            maxOutput = root.longOrNull("maxOutput"),
            vision = root.booleanOr("vision", false),
            audioIn = root.booleanOr("audioIn", false),
            fileIn = root.booleanOr("fileIn", false),
            tools = root.booleanOr("tools", false),
            thinking = ThinkingSpec(
                form = thinking.enumOr("form", ThinkingForm.NONE),
                levels = thinking?.get("levels").asArrayOrNull()
                    ?.mapNotNull { it.stringOrNull()?.toThinkingLevelOrNull() }
                    ?: emptyList(),
                budgetMinTokens = thinking?.longOrNull("budgetMinTokens"),
                budgetMaxTokens = thinking?.longOrNull("budgetMaxTokens"),
                defaultLevel = thinking.enumOr("defaultLevel", ThinkingLevel.MEDIUM),
            ),
            source = root.enumOr("source", CapabilitySource.BUILTIN_RULE),
        )
    }

    private fun String.toThinkingLevelOrNull(): ThinkingLevel? =
        ThinkingLevel.entries.firstOrNull { it.name == this }

    private inline fun <reified T : Enum<T>> JsonObject?.enumOr(key: String, default: T): T {
        val name = this?.get(key).stringOrNull() ?: return default
        return enumValues<T>().firstOrNull { it.name == name } ?: default
    }

    private fun JsonObject.longOrNull(key: String): Long? = this[key].stringOrNull()?.toLongOrNull()

    private fun JsonObject.booleanOr(key: String, default: Boolean): Boolean =
        this[key].stringOrNull()?.toBooleanStrictOrNull() ?: default

    private fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject

    private fun JsonElement?.asArrayOrNull(): JsonArray? = this as? JsonArray

    /** JsonPrimitive.content 对数字/布尔返回字面量，对字符串返回原文；非 Primitive 返回 null。 */
    private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.content
}
