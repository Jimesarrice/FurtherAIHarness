package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.session.TASK_LIST_TOOL_NAME
import dev.aiharness.core.session.TaskItemStatus
import dev.aiharness.core.session.TaskListItem
import dev.aiharness.core.session.TaskListSnapshot
import kotlinx.serialization.json.*

/** Identity checked by the registry and loop. Direct execution cannot modify a list. */
object TaskListTool {
    val definition = ToolDefinition(
        schema = ToolSchema(
            TASK_LIST_TOOL_NAME,
            """仅为多步骤请求记录当前对话的进度。创建只传 action 和 items，例如 {"action":"create","items":["核对结果"]}。创建回执会给出 version 和 item_ids。更新只传 action、当前 version、一个 item_id 和 status，例如 {"action":"update","version":0,"item_id":"item-1","status":"IN_PROGRESS"}。取得实际结果后才标完成或受阻。此清单用于展示进度。""",
            """{"type":"object","additionalProperties":false,"properties":{"action":{"type":"string","enum":["create","update"]},"items":{"type":"array","minItems":1,"maxItems":10,"items":{"type":"string","maxLength":240}},"version":{"type":"integer","minimum":0},"item_id":{"type":"string"},"status":{"type":"string","enum":["PENDING","IN_PROGRESS","COMPLETED","BLOCKED"]}},"required":["action"]}""",
        ),
        isReadOnly = true,
        executor = ToolExecutor { ToolResult("TASK_LIST_UNAVAILABLE", isError = true) },
    )
}

/** In-memory cursor advances only after the matching ToolResult has been appended. */
internal class TaskListController(private val turnId: String) {
    private var current: TaskListSnapshot? = null
    private val committedCalls = mutableSetOf<String>()

    fun commit(callId: String, snapshot: TaskListSnapshot) {
        current = snapshot
        committedCalls += callId
    }

    fun propose(callId: String, raw: String): ToolResult = try {
        require(raw.length <= 16_384) { "TASK_LIST_ARGUMENT_LIMIT" }
        require(callId !in committedCalls) { "TASK_LIST_DUPLICATE_CALL" }
        val args = Json.parseToJsonElement(raw) as? JsonObject ?: error("TASK_LIST_ARGUMENTS")
        fun text(value: JsonElement?) = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: error("TASK_LIST_STRING_REQUIRED")
        val next = when (text(args["action"])) {
            "create" -> {
                require(args.keys == setOf("action", "items")) { "TASK_LIST_ARGUMENTS: create 只接受 action 和 items。" }
                check(current == null) { "TASK_LIST_ALREADY_CREATED" }
                val items = args["items"] as? JsonArray ?: error("TASK_LIST_ITEMS_REQUIRED")
                require(items.size in 1..TaskListSnapshot.MAX_TASK_ITEMS) { "TASK_LIST_ITEM_LIMIT" }
                TaskListSnapshot(turnId, 0, items.mapIndexed { i, item -> TaskListItem("item-${i + 1}", text(item)) })
            }
            "update" -> {
                require(args.keys == setOf("action", "version", "item_id", "status")) {
                    "TASK_LIST_ARGUMENTS: update 需要 action、version、item_id 和 status。"
                }
                val previous = current ?: error("TASK_LIST_NOT_CREATED: 先用 action=create 和 items 创建清单。")
                val version = (args["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                require(version == previous.version) { "TASK_LIST_STALE_VERSION (current=${previous.version})" }
                val itemId = text(args["item_id"])
                val status = TaskItemStatus.entries.firstOrNull { it.name == text(args["status"]) }
                    ?: error("TASK_LIST_INVALID_STATUS")
                val item = previous.items.firstOrNull { it.id == itemId } ?: error("TASK_LIST_UNKNOWN_ITEM")
                require(item.status != status) { "TASK_LIST_UNCHANGED" }
                previous.copy(version = previous.version + 1, items = previous.items.map {
                    if (it.id == itemId) it.copy(status = status) else it
                })
            }
            else -> error("TASK_LIST_UNKNOWN_ACTION")
        }
        val receipt = if (next.version == 0) "version=0; item_ids=${next.items.joinToString(",") { it.id }}"
        else "version=${next.version}"
        ToolResult(receipt, taskList = next)
    } catch (e: IllegalArgumentException) {
        // Do not echo arbitrary model arguments from parser errors.
        ToolResult(e.message?.takeIf { it.startsWith("TASK_LIST_") } ?: "TASK_LIST_INVALID_ARGUMENTS", isError = true)
    } catch (e: IllegalStateException) {
        ToolResult(e.message ?: "TASK_LIST_INVALID_ARGUMENTS", isError = true)
    }
}
