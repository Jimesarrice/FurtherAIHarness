package dev.aiharness.device

import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.data.todo.TODO_MAX_OFFSET
import dev.aiharness.core.data.todo.TODO_MAX_PAGE_SIZE
import dev.aiharness.core.data.todo.Todo
import dev.aiharness.core.data.todo.TodoDetails
import dev.aiharness.core.data.todo.TodoMutation
import dev.aiharness.core.data.todo.TodoPriority
import dev.aiharness.core.data.todo.TodoQueryScope
import dev.aiharness.core.data.todo.TodoRecurrenceValidationException
import dev.aiharness.core.data.todo.TodoRepository
import dev.aiharness.core.data.todo.TodoSource
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.TodoToolNames
import dev.aiharness.core.engine.ToolSchema
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Independent operational audit, not the Room journal used to implement undo. */
enum class TodoAuditStatus { APPLIED, READ, CONFLICT, NOT_FOUND, NO_CHANGE, ALREADY_UNDONE, INVALID, DENIED, TIMEOUT, FAILED, UNKNOWN }

class TodoTools internal constructor(
    private val repository: TodoRepository,
    private val audit: (String, String?, Long, TodoAuditStatus) -> Unit,
) {
    @Inject constructor(repository: TodoRepository, audit: ToolAuditStore) : this(repository, audit::recordTodo)

    val definitions: List<ToolDefinition> = listOf(
        definition(TodoToolNames.CREATE, "在本机创建手动待办。写入前逐次确认。", listOf("title"), EDITABLE),
        definition(TodoToolNames.QUERY, "在本机分页查询待办标题摘要和版本。必须选择 open（未完成）、completed（已完成）或 trash（回收站）。使用 next_offset 翻页。", listOf("scope"), setOf("scope", "offset", "limit")),
        definition(TodoToolNames.UPDATE, "用指定版本修改待办；只修改传入字段。due_at=null 清除截止时间并停用已启用的重复。版本冲突不自动重试。", TARGET, EDITABLE + TARGET),
        definition(TodoToolNames.COMPLETE, "用指定版本完成本次待办；若重复待办还有下一次，则将同一条待办推进到下一次并保持未完成。", TARGET, TARGET.toSet()),
        definition(TodoToolNames.DELETE, "用指定版本将待办移入回收站。", TARGET, TARGET.toSet()),
        definition(TodoToolNames.UNDO, "用写入结果里的待办 ID、版本和一次性令牌撤销。", TARGET + "undo_token", (TARGET + "undo_token").toSet()),
    )

    private fun definition(name: String, description: String, required: List<String>, keys: Set<String>): ToolDefinition {
        val write = name in TodoToolNames.writes
        val schema = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("required", JsonArray(required.map(::JsonPrimitive)))
            put("properties", buildJsonObject { keys.forEach { put(it, checkNotNull(PROPERTIES[it])) } })
        }
        return ToolDefinition(
            ToolSchema(name, description, schema.toString()),
            isReadOnly = !write,
            executor = ToolExecutor { raw -> withContext(Dispatchers.IO) { execute(name, raw, required, keys) } },
            approvalLevel = { if (write) 1 else 0 },
            approvalSummary = if (write) ({ raw: String ->
                val fields = parse(name, raw, required, keys)
                // Display JSON literals (including explicit null) without hiding fields or truncating them.
                val summary = fields.entries.filter { it.key != "undo_token" }.joinToString("\n") { (key, value) -> "$key = $value" }
                when {
                    name == TodoToolNames.UNDO -> "$summary\n使用指定的一次性令牌撤销；恢复内容由本机待办日志决定。"
                    name == TodoToolNames.COMPLETE -> "$summary\n完成本次；如果重复待办还有下一次，将推进到下一次并保持未完成。"
                    name == TodoToolNames.UPDATE && fields["due_at"] == JsonNull -> "$summary\n清除截止时间也会停用已启用的重复。"
                    else -> summary
                }
            }) else null,
            onDenied = { raw, reason ->
                val id = runCatching { parse(name, raw, required, keys).string("todo_id") }.getOrNull()
                record(name, id, System.currentTimeMillis(), if (reason.startsWith("120秒")) TodoAuditStatus.TIMEOUT else TodoAuditStatus.DENIED)
            },
            requiresConfirmation = write,
            hostTodo = true,
        )
    }

    private suspend fun execute(name: String, raw: String, required: List<String>, keys: Set<String>): ToolResult {
        val args = try { parse(name, raw, required, keys) } catch (e: IllegalArgumentException) {
            record(name, null, System.currentTimeMillis(), TodoAuditStatus.INVALID)
            return result(e.message ?: "待办参数不合法", true)
        }
        val id = args.string("todo_id")
        val version = args.long("version")
        try {
            currentCoroutineContext().ensureActive()
            if (name == TodoToolNames.QUERY) {
                val page = repository.queryPage(TodoQueryScope.valueOf(args.string("scope")!!.uppercase(Locale.ROOT)),
                    args.long("offset")?.toInt() ?: 0, args.long("limit")?.toInt() ?: TODO_MAX_PAGE_SIZE)
                val payload = buildJsonObject {
                    put("items", buildJsonArray { page.items.forEach { add(project(it)) } })
                    put("next_offset", page.nextOffset?.let(::JsonPrimitive) ?: JsonNull)
                }.toString()
                check(payload.toByteArray(Charsets.UTF_8).size <= MAX_QUERY_BYTES)
                record(name, null, System.currentTimeMillis(), TodoAuditStatus.READ)
                return result(payload)
            }
            val mutation = when (name) {
                TodoToolNames.CREATE -> repository.create(patch(TodoDetails(title = "", source = TodoSource.MANUAL), args))
                TodoToolNames.UPDATE -> {
                    val current = repository.get(id!!, includeDeleted = true)
                    when {
                        current == null -> TodoMutation.Rejected.NOT_FOUND
                        current.version != version -> TodoMutation.Rejected.CONFLICT
                        else -> repository.update(id, version!!, patch(current.details, args))
                    }
                }
                TodoToolNames.COMPLETE -> repository.complete(id!!, version!!)
                TodoToolNames.DELETE -> repository.softDelete(id!!, version!!)
                TodoToolNames.UNDO -> repository.undo(id!!, args.string("undo_token")!!, version!!)
                else -> error("Unknown TODO action")
            }
            return when (mutation) {
                is TodoMutation.Applied -> {
                    val change = mutation.change
                    record(name, change.todoId, change.at, TodoAuditStatus.APPLIED)
                    result(buildJsonObject {
                        put("status", "applied")
                        if (name == TodoToolNames.COMPLETE) {
                            put("completion", if (change.recurrenceAdvanced) "advanced_to_next_occurrence" else "completed")
                        }
                        project(mutation.todo).forEach { (key, value) -> put(key, value) }
                        // This receipt is local-provenance chat data; never pass the token to audit.
                        change.undoToken?.let { put("undo_token", it) }
                    }.toString())
                }
                is TodoMutation.Rejected -> {
                    record(name, id, System.currentTimeMillis(), TodoAuditStatus.valueOf(mutation.name))
                    result("${mutation.name}：未写入。不要自动重试；请先核对待办，再重新发起并确认。", true)
                }
            }
        } catch (_: TodoRecurrenceValidationException) {
            record(name, id, System.currentTimeMillis(), TodoAuditStatus.INVALID)
            return result("新截止时间不符合当前重复规则，未写入。请到待办页核对后再试。", true)
        } catch (e: CancellationException) {
            record(name, id, System.currentTimeMillis(), if (name in TodoToolNames.writes) TodoAuditStatus.UNKNOWN else TodoAuditStatus.FAILED)
            throw e
        } catch (_: Exception) {
            record(name, id, System.currentTimeMillis(), if (name in TodoToolNames.writes) TodoAuditStatus.UNKNOWN else TodoAuditStatus.FAILED)
            return if (name in TodoToolNames.writes) result("结果未确认，请先到待办页核对。不要自动重试。", true).copy(awaitUser = true)
            else result("读取待办失败。", true)
        }
    }

    private fun record(action: String, id: String?, at: Long, status: TodoAuditStatus) {
        // Never turn a committed Room mutation into a retryable failure when this separate DB fails.
        runCatching { audit(action, id, at, status) }
    }

    private fun patch(old: TodoDetails, args: JsonObject) = old.copy(
        title = args.string("title")?.trim() ?: old.title,
        note = args.string("note") ?: old.note,
        dueAt = if ("due_at" in args) args.long("due_at") else old.dueAt,
        priority = args.string("priority")?.let { TodoPriority.valueOf(it.uppercase(Locale.ROOT)) } ?: old.priority,
    )

    private fun project(todo: Todo) = buildJsonObject {
        val title = todo.details.title
        val count = title.codePointCount(0, title.length)
        val summary = title.substring(0, title.offsetByCodePoints(0, minOf(count, TITLE_SUMMARY_POINTS)))
        put("title_summary", if (count > TITLE_SUMMARY_POINTS) "$summary…" else summary)
        put("todo_id", todo.id)
        put("version", todo.version)
        put("completed_at", todo.completedAt?.let(::JsonPrimitive) ?: JsonNull)
        put("due_at", todo.details.dueAt?.let(::JsonPrimitive) ?: JsonNull)
        put("deleted_at", todo.deletedAt?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun parse(name: String, raw: String, required: List<String>, keys: Set<String>): JsonObject {
        require(raw.length <= 8192) { "待办参数超过长度上限" }
        val args = try { Json.parseToJsonElement(raw) as? JsonObject } catch (_: IllegalArgumentException) { null }
        requireNotNull(args) { "待办参数必须是 JSON 对象" }
        // This schema is flat; count field tokens outside string values, rejecting duplicate keys.
        require(JSON_STRING.findAll(raw).count { raw.substring(it.range.last + 1).trimStart().startsWith(':') } == args.size) {
            "待办参数不允许重复字段"
        }
        require(args.keys.all { it in keys } && required.all { it in args }) { "待办参数含未知字段或缺少必填字段" }
        require(name != TodoToolNames.UPDATE || args.keys.any { it in EDITABLE }) { "必须指定至少一个要修改的字段" }
        for ((key, value) in args) {
            val primitive = value as? JsonPrimitive
            val valid = when (key) {
                "title" -> primitive?.isString == true && primitive.content.isNotBlank() && primitive.content.length <= MAX_TITLE
                "note" -> primitive?.isString == true && primitive.content.length <= MAX_NOTE
                "todo_id", "undo_token" -> primitive?.isString == true && UUID.matches(primitive.content)
                "priority" -> primitive?.isString == true && primitive.content in setOf("low", "normal", "high")
                "scope" -> primitive?.isString == true && primitive.content in setOf("open", "completed", "trash")
                "due_at" -> value == JsonNull || args.long(key)?.let { it in 0..MAX_DUE_AT } == true
                "version" -> args.long(key)?.let { it > 0 } == true
                "limit" -> args.long(key)?.let { it in 1L..TODO_MAX_PAGE_SIZE.toLong() } == true
                "offset" -> args.long(key)?.let { it in 0L..TODO_MAX_OFFSET.toLong() } == true
                else -> false
            }
            require(valid) { "待办字段类型或范围不合法：$key" }
        }
        return args
    }

    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.takeIf { !it.isString && INTEGER.matches(it.content) }?.longOrNull
    private fun result(content: String, error: Boolean = false) = ToolResult(content, isError = error, localSources = setOf(LocalContentSource.TODO))

    private companion object {
        val EDITABLE = setOf("title", "note", "due_at", "priority")
        val TARGET = listOf("todo_id", "version")
        val UUID = Regex("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
        val INTEGER = Regex("0|[1-9][0-9]*")
        val JSON_STRING = Regex("\"(?:[^\"\\\\]|\\\\.)*\"")
        const val MAX_TITLE = 256
        const val MAX_NOTE = 2048
        const val MAX_DUE_AT = 253402300799999L // UTC year 9999
        const val TITLE_SUMMARY_POINTS = 96
        // A control character can take six JSON bytes; also leave room for fixed metadata.
        const val MAX_QUERY_BYTES = 8192
        val PROPERTIES = Json.parseToJsonElement("""{
            "title":{"type":"string","minLength":1,"maxLength":$MAX_TITLE},
            "note":{"type":"string","maxLength":$MAX_NOTE},
            "due_at":{"type":["integer","null"],"minimum":0,"maximum":$MAX_DUE_AT,"description":"UTC 毫秒；null 清除截止时间"},
            "priority":{"type":"string","enum":["low","normal","high"]},
            "todo_id":{"type":"string","format":"uuid"},
            "version":{"type":"integer","minimum":1},
            "undo_token":{"type":"string","format":"uuid"},
            "scope":{"type":"string","enum":["open","completed","trash"]},
            "offset":{"type":"integer","minimum":0,"maximum":$TODO_MAX_OFFSET},
            "limit":{"type":"integer","minimum":1,"maximum":$TODO_MAX_PAGE_SIZE}
        }""").jsonObject
    }
}
