package dev.aiharness.core.data.todo

import androidx.room.withTransaction
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.todo.TodoMutation.Rejected
import java.time.DateTimeException
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json

/** Tasks and their undo journal have the same commit boundary. */
internal class RoomTodoRepository(
    private val db: AiHarnessDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) : TodoRepository {
    private val dao = db.todoDao()

    override fun observeTodos() = dao.observeTodos().map { rows -> rows.map { it.toTodo() } }
    override fun observeTrash() = dao.observeTrash().map { rows -> rows.map { it.toTodo() } }

    override suspend fun get(id: String, includeDeleted: Boolean): Todo? =
        dao.byId(id)?.takeIf { includeDeleted || it.deletedAt == null }?.toTodo()

    override suspend fun queryPage(scope: TodoQueryScope, offset: Int, limit: Int): TodoQueryPage {
        require(offset in 0..TODO_MAX_OFFSET && limit in 1..TODO_MAX_PAGE_SIZE)
        val rows = when (scope) {
            TodoQueryScope.OPEN -> dao.pageActive(false, offset, limit + 1)
            TodoQueryScope.COMPLETED -> dao.pageActive(true, offset, limit + 1)
            TodoQueryScope.TRASH -> dao.pageTrash(offset, limit + 1)
        }
        return TodoQueryPage(rows.take(limit).map { it.toTodo() }, (offset + limit).takeIf {
            rows.size > limit && it <= TODO_MAX_OFFSET
        })
    }

    override suspend fun create(details: TodoDetails): TodoMutation.Applied = db.withTransaction {
        val normalized = details.validated().normalizeRecurrence()
        val at = now()
        val row = TodoRow(UUID.randomUUID().toString(), Json.encodeToString(TodoDetails.serializer(), normalized),
            normalized.dueAt, at, at, completedAt = null, deletedAt = null, version = 1)
        dao.insert(row)
        record(TodoAction.CREATE, row)
    }

    override suspend fun update(id: String, expectedVersion: Long, details: TodoDetails) =
        change(id, expectedVersion, TodoAction.UPDATE) { row, _ ->
            if (row.deletedAt != null) null else {
                val previous = row.details()
                val normalized = details.validated().normalizeRecurrence(previous)
                if (previous == normalized) null else row.withDetails(normalized)
            }
        }

    override suspend fun complete(id: String, expectedVersion: Long) = change(id, expectedVersion, TodoAction.COMPLETE) { row, at ->
        if (row.deletedAt != null || row.completedAt != null) null else {
            val details = row.details()
            val anchor = details.recurrenceAnchor
            val nextDue = if (anchor != null && row.dueAt != null) {
                details.recurrenceRule?.let { TodoRecurrence.parse(it) }
                    ?.nextOccurrence(anchor.dueAt, ZoneId.of(anchor.zoneId), maxOf(at, row.dueAt))
            } else null
            if (nextDue == null) row.copy(completedAt = at) else row.withDetails(details.copy(dueAt = nextDue))
        }
    }

    override suspend fun softDelete(id: String, expectedVersion: Long) = change(id, expectedVersion, TodoAction.DELETE) { row, at ->
        if (row.deletedAt != null) null else row.copy(deletedAt = at)
    }

    override suspend fun restore(id: String, expectedVersion: Long) = change(id, expectedVersion, TodoAction.RESTORE) { row, _ ->
        if (row.deletedAt == null) null else row.copy(deletedAt = null)
    }

    override suspend fun undo(id: String, token: String, expectedVersion: Long?): TodoMutation = db.withTransaction {
        val entry = dao.findUndo(id, token) ?: return@withTransaction Rejected.NOT_FOUND
        if (entry.consumedAt != null) return@withTransaction Rejected.ALREADY_UNDONE
        val current = dao.byId(id) ?: return@withTransaction Rejected.CONFLICT
        if (current.version != entry.afterVersion || (expectedVersion != null && current.version != expectedVersion)) {
            return@withTransaction Rejected.CONFLICT
        }
        val at = now()
        val restored = if (entry.action == TodoAction.CREATE.name) {
            current.copy(deletedAt = at)
        } else {
            Json.decodeFromString(TodoRow.serializer(), checkNotNull(entry.beforeJson)).also {
                check(it.id == id && it.version == current.version - 1) { "Undo snapshot does not match the task" }
            }
        }
        val next = restored.nextVersion(current, at)
        if (!replace(current, next)) return@withTransaction Rejected.CONFLICT
        check(dao.consumeUndo(token, at) == 1) { "Undo record changed during transaction" }
        record(TodoAction.UNDO, next)
    }

    private suspend fun change(
        id: String, expectedVersion: Long, action: TodoAction, modify: (TodoRow, Long) -> TodoRow?,
    ): TodoMutation = db.withTransaction {
        val current = dao.byId(id) ?: return@withTransaction Rejected.NOT_FOUND
        if (current.version != expectedVersion) return@withTransaction Rejected.CONFLICT
        val at = now()
        val next = modify(current, at)?.nextVersion(current, at) ?: return@withTransaction Rejected.NO_CHANGE
        if (!replace(current, next)) return@withTransaction Rejected.CONFLICT
        record(action, next, current)
    }

    private suspend fun replace(current: TodoRow, next: TodoRow): Boolean {
        val changed = dao.replace(
            current.id, current.version, next.detailsJson, next.dueAt, next.updatedAt, next.completedAt, next.deletedAt,
        ) == 1
        if (changed && (current.dueAt != next.dueAt || current.reminderEligible != next.reminderEligible) &&
            (current.details().recurrenceAnchor != null || next.details().recurrenceAnchor != null)
        ) {
            db.todoReminderDao().invalidate(current.id)
        }
        return changed
    }

    private val TodoRow.reminderEligible: Boolean
        get() = dueAt != null && completedAt == null && deletedAt == null

    private suspend fun record(action: TodoAction, row: TodoRow, before: TodoRow? = null): TodoMutation.Applied {
        val changeId = UUID.randomUUID().toString()
        dao.recordChange(TodoChangeRow(changeId, row.id, action.name, row.updatedAt, row.version,
            before?.let { Json.encodeToString(TodoRow.serializer(), it) }))
        return TodoMutation.Applied(row.toTodo(), TodoChange(
            action, row.id, row.updatedAt, changeId.takeUnless { action == TodoAction.UNDO },
            recurrenceAdvanced = action == TodoAction.COMPLETE && row.completedAt == null,
        ))
    }

    private fun TodoRow.nextVersion(current: TodoRow, at: Long): TodoRow {
        check(current.version < Long.MAX_VALUE) { "Task version exhausted" }
        return copy(updatedAt = at, version = current.version + 1)
    }

    private fun TodoRow.details() = Json.decodeFromString(TodoDetails.serializer(), detailsJson)

    private fun TodoRow.withDetails(details: TodoDetails) = copy(
        detailsJson = Json.encodeToString(TodoDetails.serializer(), details), dueAt = details.dueAt,
    )

    private fun TodoRow.toTodo() = Todo(id, details(), createdAt, updatedAt, completedAt, deletedAt, version)

    private fun TodoDetails.normalizeRecurrence(previous: TodoDetails? = null): TodoDetails {
        val saved = previous?.recurrenceAnchor
        val requested = recurrenceAnchor
        if (saved == null && requested == null) return this // Legacy rule strings are inert.
        if (saved != null && (dueAt == null || recurrenceRule == null)) {
            return copy(recurrenceRule = null, recurrenceAnchor = null)
        }
        if (previous != null && saved != null && dueAt == previous.dueAt && recurrenceRule == previous.recurrenceRule) {
            return copy(recurrenceAnchor = saved)
        }

        val due = dueAt ?: throw TodoRecurrenceValidationException()
        val input = saved ?: checkNotNull(requested)
        if (saved == null && input.dueAt != due) throw TodoRecurrenceValidationException()
        val rule = recurrenceRule?.let { TodoRecurrence.parse(it) } ?: throw TodoRecurrenceValidationException()
        val zone = try {
            ZoneId.of(input.zoneId)
        } catch (_: DateTimeException) {
            throw TodoRecurrenceValidationException()
        }
        if (!rule.acceptsAnchor(due, zone)) throw TodoRecurrenceValidationException()
        return copy(recurrenceAnchor = TodoRecurrenceAnchor(due, zone.id))
    }

    private fun TodoDetails.validated(): TodoDetails = copy(title = title.trim()).also {
        require(it.title.isNotEmpty()) { "待办标题不能为空" }
        require(it.subtasks.all { task -> task.title.isNotBlank() }) { "子任务标题不能为空" }
    }
}
