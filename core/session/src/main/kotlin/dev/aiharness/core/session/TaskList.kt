package dev.aiharness.core.session

/** Reserved host-owned task-list name (not a script, MCP, or TODO tool). */
const val TASK_LIST_TOOL_NAME = "task_list"

enum class TaskItemStatus { PENDING, IN_PROGRESS, COMPLETED, BLOCKED }

data class TaskListItem(
    val id: String,
    val text: String,
    val status: TaskItemStatus = TaskItemStatus.PENDING,
)

/** [version] starts at zero and advances once per durable update. */
data class TaskListSnapshot(val turnId: String, val version: Int, val items: List<TaskListItem>) {
    init {
        require(turnId.isNotBlank() && turnId.length <= 128)
        require(version in 0..10_000)
        require(items.size in 1..MAX_TASK_ITEMS)
        require(items.map { it.id }.distinct().size == items.size)
        require(items.all { ID_PATTERN.matches(it.id) })
        require(items.all { it.text.isNotBlank() && it.text.length <= MAX_ITEM_TEXT &&
            it.text.none { c -> c.isISOControl() || c == ' ' || c == ' ' } })
        require(items.count { it.status == TaskItemStatus.IN_PROGRESS } <= 1)
    }

    companion object {
        const val MAX_TASK_ITEMS = 10
        const val MAX_ITEM_TEXT = 240
        private val ID_PATTERN = Regex("[a-z][a-z0-9_-]{0,31}")
    }
}

data class TaskListDisplay(val snapshot: TaskListSnapshot, val terminalReason: String? = null) {
    val interrupted: Boolean
        get() = terminalReason !in setOf("STOP", "complete", "task_list_budget", "task_list_await_user")
}

/** Replays only the visible branch; text, recovery receipts and frozen forks cannot supply snapshots. */
object TaskListProjection {
    fun derive(events: List<LoggedEvent>): TaskListDisplay? {
        val sessionId = events.firstOrNull()?.sessionId ?: return null
        val visible = ArrayList<LoggedEvent>()
        for (logged in events) {
            if (logged.sessionId != sessionId) continue
            val rewind = logged.event as? SessionEvent.HistoryRewind
            if (rewind != null) visible.removeAll { it.seq >= rewind.fromSeq }
            else visible += logged
        }
        var turn: String? = null
        var display: TaskListDisplay? = null
        var current: TaskListSnapshot? = null
        var calls = emptySet<String>()
        val answered = mutableSetOf<String>()
        for (logged in visible) {
            when (val event = logged.event) {
                is SessionEvent.TurnStart -> {
                    turn = event.turnId
                    current = null
                    calls = emptySet()
                    answered.clear()
                }
                is SessionEvent.AssistantStep -> calls = event.toolCalls.filter { it.name == TASK_LIST_TOOL_NAME }.mapTo(hashSetOf()) { it.id }
                is SessionEvent.ToolResult -> {
                    if (event.callId !in calls || event.callId in answered || event.isError) continue
                    val next = event.taskList?.takeIf { it.turnId == turn } ?: continue
                    val previous = current
                    val valid = if (previous == null) next.version == 0 && next.items.all { it.status == TaskItemStatus.PENDING }
                    else next.version == previous.version + 1 && next.items.size == previous.items.size &&
                        next.items.zip(previous.items).all { (a, b) -> a.id == b.id && a.text == b.text } &&
                        next.items.zip(previous.items).count { (a, b) -> a.status != b.status } == 1
                    if (!valid) continue
                    answered += event.callId
                    current = next
                    display = TaskListDisplay(next)
                }
                is SessionEvent.TurnEnd -> if (event.turnId == turn) {
                    if (display?.snapshot?.turnId == turn) display = display?.copy(terminalReason = event.reason)
                    turn = null
                    calls = emptySet()
                }
                else -> Unit
            }
        }
        return display
    }
}
