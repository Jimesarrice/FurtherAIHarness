package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * DeepSeek 官方工具的后端契约（由 app 层用 ProviderRepository + DeepSeekApi 实现）。
 *
 * agent 层只负责工具 schema、参数校验、审批属性与错误回喂，不依赖具体网络实现，
 * 因此本地模型与云端模型看到的是同一套 Skill。
 */
interface DeepSeekToolBackend {
    suspend fun isAvailable(): Boolean
    suspend fun search(query: String, count: Int, needContent: Boolean): String
    suspend fun fetch(url: String): String
    suspend fun ocr(filePath: String, richLayout: Boolean): String
    suspend fun analyzeFile(filePath: String, question: String, richLayout: Boolean): String
    suspend fun files(): String
    suspend fun deleteFile(fileId: String): String
    suspend fun balance(): String
    suspend fun models(): String
}

/** 聊天层一次任务可用的 DeepSeek Skill 集合。 */
interface DeepSeekChatTools {
    suspend fun isAvailable(): Boolean
    fun definitions(): List<ToolDefinition>
}

/**
 * 把 DeepSeek 官方接口包装为模型可调用的工具。
 *
 * 是否调用完全由模型决定（AgentLoop 只负责执行与回喂）；除文件删除外均为只读自动放行，
 * 文件删除走审批门。所有错误都转成 ToolResult(isError=true)，模型可据此自纠。
 */
object DeepSeekTools {

    fun definitions(backend: DeepSeekToolBackend): List<ToolDefinition> = listOf(
        ToolDefinition(
            schema = ToolSchema(
                name = "deepseek_search",
                description = "用 DeepSeek 官方搜索引擎搜索网页，返回标题、链接、摘要与评分。适合新闻、时效信息和深度检索。",
                parametersJson = """{"type":"object","properties":{"query":{"type":"string","description":"搜索词，1-128 字符"},"count":{"type":"integer","description":"返回条数 1-50","default":8},"need_content":{"type":"boolean","description":"是否返回网页正文","default":false}},"required":["query"]}""",
            ),
            isReadOnly = true,
            executor = ToolExecutor { args ->
                val o = parseArgs(args) ?: return@ToolExecutor badArgs()
                val query = o.str("query")?.takeIf { it.isNotBlank() } ?: return@ToolExecutor badArgs("缺少 query")
                val count = (o["count"]?.jsonPrimitive?.intOrNull ?: 8).coerceIn(1, 50)
                val needContent = o["need_content"]?.jsonPrimitive?.booleanOrNull ?: false
                call { backend.search(query, count, needContent) }
            },
        ),
        ToolDefinition(
            schema = ToolSchema(
                name = "deepseek_fetch",
                description = "抓取一个网页并返回 Markdown 正文，适合阅读链接或核对搜索结果原文。",
                parametersJson = """{"type":"object","properties":{"url":{"type":"string","description":"http/https URL"}},"required":["url"]}""",
            ),
            isReadOnly = true,
            executor = ToolExecutor { args ->
                val o = parseArgs(args) ?: return@ToolExecutor badArgs()
                val url = o.str("url")?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    ?: return@ToolExecutor badArgs("缺少 http/https URL")
                call { backend.fetch(url) }
            },
        ),
        ToolDefinition(
            schema = ToolSchema(
                name = "deepseek_ocr",
                description = "用 DeepSeek OCR 识别 PDF/Word/PowerPoint/图片中的文字，按页返回。",
                parametersJson = """{"type":"object","properties":{"file_path":{"type":"string","description":"本机可读文件路径"},"rich_layout":{"type":"boolean","description":"true=图文混排识别，false=仅文字","default":false}},"required":["file_path"]}""",
            ),
            isReadOnly = true,
            executor = ToolExecutor { args ->
                val o = parseArgs(args) ?: return@ToolExecutor badArgs()
                val path = o.str("file_path")?.takeIf { it.isNotBlank() } ?: return@ToolExecutor badArgs("缺少 file_path")
                val rich = o["rich_layout"]?.jsonPrimitive?.booleanOrNull ?: false
                call { backend.ocr(path, rich) }
            },
        ),
        ToolDefinition(
            schema = ToolSchema(
                name = "deepseek_file_analyze",
                description = "把本机文件上传到 DeepSeek Files API 并针对文件内容提问，返回模型回答。支持 PDF/Office/文本/图片。",
                parametersJson = """{"type":"object","properties":{"file_path":{"type":"string","description":"本机可读文件路径"},"question":{"type":"string","description":"针对文件的问题"},"rich_layout":{"type":"boolean","description":"文档是否保留图片布局","default":false}},"required":["file_path","question"]}""",
            ),
            isReadOnly = true,
            executor = ToolExecutor { args ->
                val o = parseArgs(args) ?: return@ToolExecutor badArgs()
                val path = o.str("file_path")?.takeIf { it.isNotBlank() } ?: return@ToolExecutor badArgs("缺少 file_path")
                val question = o.str("question")?.takeIf { it.isNotBlank() } ?: return@ToolExecutor badArgs("缺少 question")
                val rich = o["rich_layout"]?.jsonPrimitive?.booleanOrNull ?: false
                call { backend.analyzeFile(path, question, rich) }
            },
        ),
        ToolDefinition(
            schema = ToolSchema(
                name = "deepseek_files",
                description = "列出当前 DeepSeek 账户已上传的文件（file_id、名称、大小、用途）。",
                parametersJson = """{"type":"object","properties":{}}""",
            ),
            isReadOnly = true,
            executor = ToolExecutor { call { backend.files() } },
        ),
        ToolDefinition(
            schema = ToolSchema(
                name = "deepseek_file_delete",
                description = "删除一个已上传的 DeepSeek 文件（需要审批）。",
                parametersJson = """{"type":"object","properties":{"file_id":{"type":"string"}},"required":["file_id"]}""",
            ),
            isReadOnly = false,
            executor = ToolExecutor { args ->
                val o = parseArgs(args) ?: return@ToolExecutor badArgs()
                val id = o.str("file_id")?.takeIf { it.isNotBlank() }
                    ?: return@ToolExecutor badArgs("缺少 file_id")
                call { backend.deleteFile(id) }
            },
        ),
        ToolDefinition(
            schema = ToolSchema(
                name = "deepseek_balance",
                description = "查询当前 DeepSeek 账户余额（可用状态、币种、总额、赠金、充值余额）。",
                parametersJson = """{"type":"object","properties":{}}""",
            ),
            isReadOnly = true,
            executor = ToolExecutor { call { backend.balance() } },
        ),
        ToolDefinition(
            schema = ToolSchema(
                name = "deepseek_models",
                description = "列出 DeepSeek 官方可用模型及其上下文窗口、输出上限、输入模态和推理强度档位。",
                parametersJson = """{"type":"object","properties":{}}""",
            ),
            isReadOnly = true,
            executor = ToolExecutor { call { backend.models() } },
        ),
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun parseArgs(args: String): JsonObject? =
        runCatching { json.parseToJsonElement(args.ifBlank { "{}" }).jsonObject }.getOrNull()

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private fun badArgs(message: String? = null): ToolResult =
        ToolResult("DeepSeek 工具参数错误${message?.let { "：$it" } ?: ""}", isError = true)

    private suspend fun call(block: suspend () -> String): ToolResult = try {
        ToolResult(block())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: dev.aiharness.core.engine.OutboundPrivacyDenied) {
        throw e
    } catch (e: Exception) {
        ToolResult("DeepSeek 工具执行失败：${e.message ?: e.toString()}", isError = true)
    }
}
