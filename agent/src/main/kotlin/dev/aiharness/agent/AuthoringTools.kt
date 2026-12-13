package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 极客模式的“自造能力”工具：模型可以把一套新玩法写成 Skill，或登记一个 MCP 服务器。
 * 写入由宿主回调完成（App 层持久化到 DataStore），agent 本身不碰存储。
 */
object AuthoringTools {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun skillCreate(onCreate: suspend (CustomSkill) -> Unit): ToolDefinition = ToolDefinition(
        schema = ToolSchema(
            name = "skill_create",
            description = "创建一个新的自定义 Skill。仅在你已经明确用户要的流程时调用；创建后需下一轮才会出现在提示词中。",
            parametersJson = """{
              "type":"object",
              "properties":{
                "name":{"type":"string","description":"Skill 名称"},
                "description":{"type":"string","description":"一句话用途"},
                "instructions":{"type":"string","description":"给模型的步骤与约束"},
                "tools":{"type":"array","items":{"type":"string"},"description":"该 Skill 需要的工具名"}
              },
              "required":["name","instructions"]
            }""",
        ),
        isReadOnly = false,
        executor = ToolExecutor { args ->
            val obj = runCatching { json.parseToJsonElement(args).jsonObject }.getOrNull()
                ?: return@ToolExecutor ToolResult("创建失败：参数不是合法 JSON", isError = true)
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@ToolExecutor ToolResult("创建失败：缺少 name", isError = true)
            val instructions = obj["instructions"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: return@ToolExecutor ToolResult("创建失败：缺少 instructions", isError = true)
            val tools = (obj["tools"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                .orEmpty()
            val skill = CustomSkill(
                id = "model-${System.currentTimeMillis()}",
                name = name,
                description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                instructions = instructions,
                tools = tools,
            )
            runCatching { onCreate(skill) }
                .map { ToolResult("已创建 Skill：${skill.name}（${skill.id}）") }
                .getOrElse { ToolResult("创建 Skill 失败：${it.message}", isError = true) }
        },
    )

    fun mcpAdd(onAdd: suspend (McpServerConfig) -> Unit): ToolDefinition = ToolDefinition(
        schema = ToolSchema(
            name = "mcp_add",
            description = "登记一个 MCP 服务器（HTTP JSON-RPC）。只在用户明确给出 URL 时调用；下一轮会尝试发现其工具。",
            parametersJson = """{
              "type":"object",
              "properties":{
                "name":{"type":"string"},
                "url":{"type":"string","description":"http(s) MCP 端点"},
                "apiKey":{"type":"string","description":"可选 Bearer Key"}
              },
              "required":["name","url"]
            }""",
        ),
        isReadOnly = false,
        executor = ToolExecutor { args ->
            val obj = runCatching { json.parseToJsonElement(args).jsonObject }.getOrNull()
                ?: return@ToolExecutor ToolResult("登记失败：参数不是合法 JSON", isError = true)
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@ToolExecutor ToolResult("登记失败：缺少 name", isError = true)
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.startsWith("http") }
                ?: return@ToolExecutor ToolResult("登记失败：url 必须是 http(s)", isError = true)
            val server = McpServerConfig(
                id = "mcp-${System.currentTimeMillis()}",
                name = name,
                url = url,
                apiKey = obj["apiKey"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
            )
            runCatching { onAdd(server) }
                .map { ToolResult("已登记 MCP 服务器：${server.name}") }
                .getOrElse { ToolResult("登记 MCP 失败：${it.message}", isError = true) }
        },
    )
}
