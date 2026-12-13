package dev.aiharness.agent.workspace

import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.workspace.WorkspaceStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 工作区五工具（M3 内核，R11–R13 的 Agent 侧）。
 *
 * 只读工具：doc_read / library_search / meeting_read，审批门自动放行。
 * 写类工具：doc_write / doc_edit，isReadOnly=false → ApprovalGate Ask（fail-closed）。
 * 所有错误包装为 ToolResult(isError=true) 回喂模型，不抛出中断循环。
 */

private val json = Json { ignoreUnknownKeys = true; isLenient = true }

private fun parseObject(argumentsJson: String): JsonObject? = try {
    json.parseToJsonElement(argumentsJson).jsonObject
} catch (_: Exception) {
    null
}

private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

private fun JsonObject.int(key: String, default: Int): Int =
    this[key]?.jsonPrimitive?.intOrNull ?: default

class DocReadTool(private val store: WorkspaceStore) {

    val definition: ToolDefinition = ToolDefinition(
        schema = ToolSchema(
            name = "doc_read",
            description = "按 id 或标题读取工作区文档的 Markdown 全文。",
            parametersJson = """{"type":"object","properties":{"id_or_title":{"type":"string"}},"required":["id_or_title"]}""",
        ),
        isReadOnly = true,
        isConcurrencySafe = true,
        executor = ToolExecutor { args -> run(args) },
    )

    suspend fun run(argumentsJson: String): ToolResult {
        val obj = parseObject(argumentsJson) ?: return ToolResult("读取失败：参数非法 JSON", isError = true)
        val key = obj.string("id_or_title")?.trim()
            ?: return ToolResult("读取失败：缺少 id_or_title 参数", isError = true)
        if (key.isEmpty()) return ToolResult("读取失败：id_or_title 不能为空", isError = true)
        val doc = store.readDoc(key) ?: return ToolResult("未找到文档：$key", isError = true)
        return ToolResult("# ${doc.title}\n\nid=${doc.id} · v${doc.version}\n\n${doc.content}",
            localSources = if (doc.id.startsWith("meeting-")) setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING) else emptySet())
    }
}

class DocWriteTool(private val store: WorkspaceStore) {

    val definition: ToolDefinition = ToolDefinition(
        schema = ToolSchema(
            name = "doc_write",
            description = "优先用此工具将写作内容保存为工作区Markdown（默认.md）文档。新建文档或按同名标题覆盖；已有文档先用doc_read读取，修改优先doc_edit。写操作遵循当前审批策略。",
            parametersJson = """{"type":"object","properties":{"title":{"type":"string"},"content":{"type":"string"}},"required":["title","content"]}""",
        ),
        isReadOnly = false,
        isConcurrencySafe = false,
        executor = ToolExecutor { args -> run(args) },
    )

    suspend fun run(argumentsJson: String): ToolResult {
        val obj = parseObject(argumentsJson) ?: return ToolResult("写入失败：参数非法 JSON", isError = true)
        val title = obj.string("title")?.trim()
            ?: return ToolResult("写入失败：缺少 title 参数", isError = true)
        val content = obj.string("content")
            ?: return ToolResult("写入失败：缺少 content 参数", isError = true)
        if (title.isEmpty()) return ToolResult("写入失败：title 不能为空", isError = true)
        if (content.isBlank()) return ToolResult("写入失败：content 不能为空", isError = true)
        val doc = store.writeDoc(title, content)
        return ToolResult("已保存文档「${doc.title}」（id=${doc.id}，v${doc.version}）"+doc.undoToken?.let{"\nundo_token=$it"}.orEmpty())
    }
}

class DocEditTool(private val store: WorkspaceStore) {

    val definition: ToolDefinition = ToolDefinition(
        schema = ToolSchema(
            name = "doc_edit",
            description = "先doc_read读取，再按id或标题更新工作区Markdown文档正文；保留原有标题、列表、表格等结构。文档不存在时返回错误；写操作遵循当前审批策略。",
            parametersJson = """{"type":"object","properties":{"id_or_title":{"type":"string"},"content":{"type":"string"}},"required":["id_or_title","content"]}""",
        ),
        isReadOnly = false,
        isConcurrencySafe = false,
        executor = ToolExecutor { args -> run(args) },
    )

    suspend fun run(argumentsJson: String): ToolResult {
        val obj = parseObject(argumentsJson) ?: return ToolResult("编辑失败：参数非法 JSON", isError = true)
        val key = obj.string("id_or_title")?.trim()
            ?: return ToolResult("编辑失败：缺少 id_or_title 参数", isError = true)
        val content = obj.string("content")
            ?: return ToolResult("编辑失败：缺少 content 参数", isError = true)
        if (key.isEmpty()) return ToolResult("编辑失败：id_or_title 不能为空", isError = true)
        if (content.isBlank()) return ToolResult("编辑失败：content 不能为空", isError = true)
        val doc = store.editDoc(key, content) ?: return ToolResult("未找到文档：$key", isError = true)
        return ToolResult("已更新文档「${doc.title}」（id=${doc.id}，v${doc.version}）"+doc.undoToken?.let{"\nundo_token=$it"}.orEmpty())
    }
}

class LibrarySearchTool(private val store: WorkspaceStore) {

    val definition: ToolDefinition = ToolDefinition(
        schema = ToolSchema(
            name = "library_search",
            description = "检索本地资料库，返回带来源编号的标题与片段；回答须引用 [n]。",
            parametersJson = """{"type":"object","properties":{"query":{"type":"string"},"top_k":{"type":"integer","default":5}},"required":["query"]}""",
        ),
        isReadOnly = true,
        isConcurrencySafe = true,
        executor = ToolExecutor { args -> run(args) },
    )

    suspend fun run(argumentsJson: String): ToolResult {
        val obj = parseObject(argumentsJson) ?: return ToolResult("检索失败：参数非法 JSON", isError = true)
        val query = obj.string("query")?.trim()
            ?: return ToolResult("检索失败：缺少 query 参数", isError = true)
        if (query.isEmpty()) return ToolResult("检索失败：query 不能为空", isError = true)
        val topK = obj.int("top_k", 5).coerceIn(1, 20)
        val hits = store.searchLibrary(query, topK)
        if (hits.isEmpty()) return ToolResult("资料库中没有找到「$query」的相关内容。")

        val builder = StringBuilder("资料库检索结果（引用时请使用 [n]）：\n")
        var truncated = false
        hits.forEachIndexed { index, hit ->
            val block = "\n[${index + 1}] ${hit.title}（来源 ${hit.itemId}）\n${hit.snippet}\n"
            if (builder.length + block.length > MAX_RESULT_CHARS) {
                truncated = true
                return@forEachIndexed
            }
            builder.append(block)
        }
        if (truncated) builder.append("\n（结果过多，已截断）")
        val sources = if (hits.any { it.itemId.startsWith("meeting-") }) setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING) else emptySet()
        return ToolResult(builder.toString(), localSources = sources)
    }

    private companion object {
        const val MAX_RESULT_CHARS = 6000
    }
}

class MeetingReadTool(private val store: WorkspaceStore) {

    val definition: ToolDefinition = ToolDefinition(
        schema = ToolSchema(
            name = "meeting_read",
            description = "读取会议纪要/转写稿；不传 id_or_title 时返回最近一次会议。",
            parametersJson = """{"type":"object","properties":{"id_or_title":{"type":"string"}}}""",
        ),
        isReadOnly = true,
        isConcurrencySafe = true,
        executor = ToolExecutor { args -> run(args) },
    )

    suspend fun run(argumentsJson: String): ToolResult {
        val obj = parseObject(argumentsJson) ?: JsonObject(emptyMap())
        val key = obj.string("id_or_title")?.trim()
        val meeting = store.readMeeting(key.takeUnless { it.isNullOrBlank() })
            ?: return ToolResult(
                if (key.isNullOrBlank()) "还没有会议记录。" else "未找到会议：$key",
                isError = key != null,
            )
        return ToolResult(
            buildString {
                append("# ${meeting.title}\n\n")
                if (meeting.summary.isNotBlank()) append("## 纪要\n\n${meeting.summary}\n\n")
                append("## 转写\n\n${meeting.transcript.take(MAX_TRANSCRIPT_CHARS)}")
                if (meeting.transcript.length > MAX_TRANSCRIPT_CHARS) append("\n\n（转写过长，已截断）")
            }
        )
    }

    private companion object {
        const val MAX_TRANSCRIPT_CHARS = 8000
    }
}
