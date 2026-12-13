package dev.aiharness.device

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** 最近一次端侧基准（本地试跑 + 进程指标），持久化到 filesDir 供设备页回显。 */
data class BenchRecord(
    val model: String,
    val kind: String,
    val layers: Int,
    val loadMs: Long,
    val tokPerSec: Double,
    val tokens: Int,
    val finish: String,
    val pssMb: Int,
    val startupMs: Long,
    val at: Long,
) {
    fun toJson(): String = buildJsonObject {
        put("model", model)
        put("kind", kind)
        put("layers", layers)
        put("loadMs", loadMs)
        put("tokPerSec", tokPerSec)
        put("tokens", tokens)
        put("finish", finish)
        put("pssMb", pssMb)
        put("startupMs", startupMs)
        put("at", at)
    }.toString()

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun file(dir: File): File = File(dir, "benchmark-last.json")

        fun read(file: File): BenchRecord? =
            runCatching { fromJson(file.readText()) }.getOrNull()

        fun fromJson(raw: String): BenchRecord? {
            val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
            val model = root["model"]?.jsonPrimitive?.contentOrNull ?: return null
            return BenchRecord(
                model = model,
                kind = root["kind"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                layers = root["layers"]?.jsonPrimitive?.intOrNull ?: 0,
                loadMs = root["loadMs"]?.jsonPrimitive?.longOrNull ?: 0,
                tokPerSec = root["tokPerSec"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                tokens = root["tokens"]?.jsonPrimitive?.intOrNull ?: 0,
                finish = root["finish"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                pssMb = root["pssMb"]?.jsonPrimitive?.intOrNull ?: 0,
                startupMs = root["startupMs"]?.jsonPrimitive?.longOrNull ?: 0,
                at = root["at"]?.jsonPrimitive?.longOrNull ?: 0,
            )
        }
    }
}
