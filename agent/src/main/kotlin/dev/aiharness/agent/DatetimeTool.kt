package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * datetime 内置工具（计划书 §4.6 P0，R9）：当前时间 / 时区换算。只读 + 并发安全。
 * 参数 timezone 可选（IANA 名，如 Asia/Shanghai）；缺省用系统时区。非法时区 → 错误结果回喂。
 */
object DatetimeTool {

    val definition: ToolDefinition = ToolDefinition(
        schema = ToolSchema(
            name = "datetime",
            description = "Get the current date and time, optionally in a specific IANA timezone (e.g. Asia/Shanghai, UTC).",
            parametersJson = """{"type":"object","properties":{"timezone":{"type":"string","description":"IANA timezone name; defaults to system zone"}},"required":[]}""",
        ),
        isReadOnly = true,
        isConcurrencySafe = true,
        executor = ToolExecutor { args -> run(args) },
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val formatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")

    fun run(argumentsJson: String): ToolResult {
        val tz = try {
            json.parseToJsonElement(argumentsJson).jsonObject["timezone"]?.jsonPrimitive?.content
        } catch (_: Exception) {
            null
        }
        val zone = try {
            if (tz.isNullOrBlank()) ZoneId.systemDefault() else ZoneId.of(tz)
        } catch (_: Exception) {
            return ToolResult("时间获取失败：非法时区 '$tz'", isError = true)
        }
        val now = ZonedDateTime.now(zone)
        return ToolResult("${now.format(formatter)} (${zone.id})")
    }
}