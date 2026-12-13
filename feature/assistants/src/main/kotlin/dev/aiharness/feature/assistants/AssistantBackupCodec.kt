package dev.aiharness.feature.assistants

import dev.aiharness.core.data.db.AssistantEntity
import java.time.OffsetDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** 助手导出/导入的纯数据编解码；导入不保留原 id，避免覆盖本机助手。 */
object AssistantBackupCodec {

    const val SCHEMA_VERSION = 1
    private const val DEFAULT_CONTEXT = 8192

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; isLenient = true }
    private val thinkingLevels = setOf("off", "low", "medium", "high", "xhigh", "max")

    data class Entry(
        val name: String,
        val systemPrompt: String,
        val defaultModelRef: String?,
        val thinkingLevel: String,
        val toolSet: List<String>,
        val contextLimit: Int,
    )

    data class DecodeResult(
        val entries: List<Entry>,
        val skipped: Int,
    )

    fun encode(assistants: List<AssistantEntity>): String {
        val root = buildJsonObject {
            put("schemaVersion", SCHEMA_VERSION)
            put("exportedAt", OffsetDateTime.now().toString())
            putJsonArray("assistants") {
                assistants.forEach { assistant ->
                    add(
                        buildJsonObject {
                            put("name", assistant.name)
                            put("systemPrompt", assistant.systemPrompt)
                            put("defaultModelRef", assistant.defaultModelRef?.let { JsonPrimitive(it) } ?: JsonNull)
                            put("thinkingLevel", assistant.thinkingLevel)
                            put("toolSet", toolSetElement(assistant.toolSetJson))
                            put("contextLimit", assistant.contextLimit)
                        }
                    )
                }
            }
        }
        return json.encodeToString(JsonObject.serializer(), root)
    }

    /** 顶层结构错误抛 IllegalArgumentException；单条非法记录计入 skipped。 */
    fun decode(text: String): DecodeResult {
        val root = json.parseToJsonElement(text) as? JsonObject
            ?: throw IllegalArgumentException("助手备份必须是 JSON 对象")
        val version = root["schemaVersion"]?.jsonPrimitive?.intOrNull
            ?: throw IllegalArgumentException("缺少 schemaVersion")
        require(version in 1..SCHEMA_VERSION) { "不支持的备份版本：$version" }
        val array = root["assistants"] as? JsonArray
            ?: throw IllegalArgumentException("缺少 assistants 数组")
        val entries = ArrayList<Entry>(array.size)
        var skipped = 0
        for (element in array) {
            val entry = parseEntry(element)
            if (entry == null) skipped++ else entries += entry
        }
        return DecodeResult(entries, skipped)
    }

    private fun parseEntry(element: kotlinx.serialization.json.JsonElement): Entry? {
        val obj = element as? JsonObject ?: return null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val prompt = obj["systemPrompt"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val model = obj["defaultModelRef"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val thinking = obj["thinkingLevel"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it in thinkingLevels } ?: "medium"
        val context = obj["contextLimit"]?.jsonPrimitive?.intOrNull
            ?.coerceIn(1024, 1_048_576) ?: DEFAULT_CONTEXT
        val tools = (obj["toolSet"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            ?.distinct()
            .orEmpty()
        return Entry(name, prompt, model, thinking, tools, context)
    }

    private fun toolSetElement(raw: String): JsonArray {
        val tools = runCatching {
            json.parseToJsonElement(raw).jsonArray
                .mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                .distinct()
        }.getOrDefault(emptyList())
        return buildJsonArray { tools.forEach { add(JsonPrimitive(it)) } }
    }
}
