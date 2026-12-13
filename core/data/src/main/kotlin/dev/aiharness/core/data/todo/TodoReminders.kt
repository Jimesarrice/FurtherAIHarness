package dev.aiharness.core.data.todo

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.withTransaction
import dev.aiharness.core.data.db.AiHarnessDatabase
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged

private const val PENDING = "PENDING"
private const val CLAIMED = "CLAIMED"
private const val SKIPPED = "SKIPPED"
private const val INVALIDATED = "INVALIDATED"
private const val HOUR = 3_600_000L

/** The platform supplies the clock and installation/boot identity, not notification contents. */
data class TodoReminderTicket(val todoId: String, val token: String, val fireAt: Long)
enum class TodoReminderAction { COMPLETE, SNOOZE }

/** Acknowledge this generation only after both platform cancellations succeed. */
data class TodoReminderCancellation(val todoId: String, val token: String)

data class TodoReminderPlan(
    val future: List<TodoReminderTicket>,
    val cancelAlarms: Set<String>,
    val cancelNotifications: Set<String>,
    val invalidatedCancellations: List<TodoReminderCancellation>,
)

@Entity(
    tableName = "todo_reminders",
    foreignKeys = [ForeignKey(entity = TodoRow::class, parentColumns = ["id"], childColumns = ["todo_id"], onDelete = ForeignKey.CASCADE)],
)
internal data class TodoReminderRow(
    @PrimaryKey @ColumnInfo(name = "todo_id") val todoId: String,
    @ColumnInfo(name = "due_at") val dueAt: Long,
    @ColumnInfo(name = "fire_at") val fireAt: Long,
    val token: String,
    val epoch: String?,
    val state: String,
    @ColumnInfo(name = "delivered_version") val deliveredVersion: Long? = null,
) {
    fun ticket() = TodoReminderTicket(todoId, token, fireAt)
}

internal data class TodoReminderCandidate(
    val id: String,
    @ColumnInfo(name = "due_at") val dueAt: Long,
    @ColumnInfo(name = "row_version") val version: Long,
)

@Dao
internal interface TodoReminderDao {
    @Query("SELECT id, due_at, row_version FROM todos WHERE due_at IS NOT NULL AND completed_at IS NULL AND deleted_at IS NULL ORDER BY id")
    fun observeCandidates(): Flow<List<TodoReminderCandidate>>

    @Query("SELECT id, due_at, row_version FROM todos WHERE due_at IS NOT NULL AND completed_at IS NULL AND deleted_at IS NULL")
    suspend fun candidates(): List<TodoReminderCandidate>

    @Query("SELECT * FROM todo_reminders")
    suspend fun all(): List<TodoReminderRow>

    @Query("SELECT * FROM todo_reminders WHERE todo_id = :id")
    suspend fun byId(id: String): TodoReminderRow?

    @Upsert suspend fun put(row: TodoReminderRow)

    // Retain the old generation so reconciliation can cancel its platform alarm and notification.
    @Query("UPDATE todo_reminders SET state = '$INVALIDATED', delivered_version = NULL WHERE todo_id = :id")
    suspend fun invalidate(id: String)

    @Query("DELETE FROM todo_reminders WHERE todo_id = :id")
    suspend fun remove(id: String)

    @Query("DELETE FROM todo_reminders WHERE todo_id = :id AND token = :token AND state = '$INVALIDATED'")
    suspend fun acknowledgeCancellation(id: String, token: String): Int
}

/** Owns the transaction boundary for delivery and notification actions. */
class TodoReminders internal constructor(private val db: AiHarnessDatabase, private val todos: TodoRepository) {
    private val dao = db.todoReminderDao()
    fun observeChanges(): Flow<*> = dao.observeCandidates().distinctUntilChanged()

    suspend fun reconcile(now: Long, epoch: String, enabled: Boolean): TodoReminderPlan = db.withTransaction {
        val candidates = dao.candidates().associateBy { it.id }
        val existing = dao.all().associateBy { it.todoId }
        val alarms = linkedSetOf<String>()
        val notifications = linkedSetOf<String>()
        val future = mutableListOf<TodoReminderTicket>()
        val invalidated = existing.values.filter { it.state == INVALIDATED }
            .map { TodoReminderCancellation(it.todoId, it.token) }
        for (id in existing.keys - candidates.keys) {
            if (existing.getValue(id).state == INVALIDATED) continue
            dao.remove(id)
            alarms += id
            notifications += id
        }
        for ((id, todo) in candidates) {
            val old = existing[id]
            if (old?.state == INVALIDATED) continue
            val row = if (old == null || old.dueAt != todo.dueAt) {
                if (old != null) notifications += id
                fresh(id, todo.dueAt, todo.dueAt, now, epoch, enabled)
            } else when (old.state) {
                CLAIMED -> if (!enabled || old.deliveredVersion != todo.version || old.epoch != epoch) {
                    notifications += id
                    old.copy(state = SKIPPED, deliveredVersion = null)
                } else old
                PENDING -> when {
                    old.fireAt <= now && (!enabled || old.epoch != epoch || now - old.fireAt > HOUR) -> old.copy(state = SKIPPED)
                    old.fireAt > now && old.epoch != epoch.takeIf { enabled } ->
                        old.copy(epoch = epoch.takeIf { enabled }, token = UUID.randomUUID().toString())
                    else -> old
                }
                else -> old
            }
            if (old != row) dao.put(row)
            if (enabled && row.state == PENDING && row.fireAt > now) future += row.ticket()
            else if (!enabled || row.state != PENDING) alarms += id
        }
        TodoReminderPlan(future, alarms, notifications, invalidated)
    }

    suspend fun acknowledgeCancellation(request: TodoReminderCancellation): Boolean =
        dao.acknowledgeCancellation(request.todoId, request.token) == 1

    /** Mark before posting so repeats (including restarts) cannot produce another notification. */
    suspend fun claim(ticket: TodoReminderTicket, now: Long, epoch: String, enabled: Boolean): Boolean = db.withTransaction {
        val row = dao.byId(ticket.todoId) ?: return@withTransaction false
        if (row.ticket() != ticket || row.epoch != epoch || row.state != PENDING || now < row.fireAt) return@withTransaction false
        val todo = db.todoDao().byId(ticket.todoId)
        val deliver = enabled && now - row.fireAt <= HOUR && todo != null && todo.dueAt == row.dueAt &&
            todo.completedAt == null && todo.deletedAt == null
        dao.put(row.copy(state = if (deliver) CLAIMED else SKIPPED, deliveredVersion = todo?.version?.takeIf { deliver }))
        deliver
    }

    suspend fun act(ticket: TodoReminderTicket, action: TodoReminderAction, now: Long, epoch: String): Boolean = db.withTransaction {
        val row = dao.byId(ticket.todoId) ?: return@withTransaction false
        if (row.ticket() != ticket || row.state != CLAIMED || row.epoch != epoch) return@withTransaction false
        val todo = db.todoDao().byId(ticket.todoId) ?: return@withTransaction false
        if (row.deliveredVersion != todo.version || todo.dueAt != row.dueAt || todo.completedAt != null || todo.deletedAt != null)
            return@withTransaction false
        when (action) {
            TodoReminderAction.COMPLETE -> {
                if (todos.complete(todo.id, todo.version) !is TodoMutation.Applied) return@withTransaction false
                // Recurring completion already invalidated this row in the todo transaction.
                // Keep that marker until platform cancellation is acknowledged, even if the user undoes first.
                if (dao.byId(todo.id)?.state != INVALIDATED) dao.remove(todo.id)
            }
            TodoReminderAction.SNOOZE -> {
                check(now <= Long.MAX_VALUE - HOUR)
                dao.put(fresh(todo.id, row.dueAt, now + HOUR, now, epoch, enabled = true))
                // Audit only; a consumed record cannot act as an undo token.
                db.todoDao().recordChange(TodoChangeRow(UUID.randomUUID().toString(), todo.id, "SNOOZE", now,
                    todo.version, beforeJson = null, consumedAt = now))
            }
        }
        true
    }

    private fun fresh(id: String, due: Long, fire: Long, now: Long, epoch: String, enabled: Boolean) =
        TodoReminderRow(id, due, fire, UUID.randomUUID().toString(), epoch.takeIf { enabled },
            if (fire > now) PENDING else SKIPPED)
}
