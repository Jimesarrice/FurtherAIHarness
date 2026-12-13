package dev.aiharness.core.data.todo

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
enum class TodoPriority { LOW, NORMAL, HIGH }

@Serializable
enum class TodoSource { MANUAL, MEETING, MAIL, NOTIFICATION }

@Serializable
data class TodoSubtask(val title: String, val completed: Boolean = false)

/** The original deadline and fixed wall-clock zone of an active series. */
@Serializable
data class TodoRecurrenceAnchor(val dueAt: Long, val zoneId: String)

/** A recurrence edit that was rejected before any write committed. */
class TodoRecurrenceValidationException : IllegalArgumentException("Invalid todo recurrence or deadline")

@Serializable
data class TodoDetails(
    val title: String,
    val note: String = "",
    val dueAt: Long? = null,
    val priority: TodoPriority = TodoPriority.NORMAL,
    val tags: List<String> = emptyList(),
    val source: TodoSource = TodoSource.MANUAL,
    val sourceRef: String? = null,
    val subtasks: List<TodoSubtask> = emptyList(),
    /** A legacy rule without an anchor is stored but not active. */
    val recurrenceRule: String? = null,
    val recurrenceAnchor: TodoRecurrenceAnchor? = null,
)

data class Todo(
    val id: String,
    val details: TodoDetails,
    val createdAt: Long,
    val updatedAt: Long,
    val completedAt: Long?,
    val deletedAt: Long?,
    val version: Long,
)

enum class TodoAction { CREATE, UPDATE, COMPLETE, DELETE, RESTORE, UNDO }

enum class TodoQueryScope { OPEN, COMPLETED, TRASH }
data class TodoQueryPage(val items: List<Todo>, val nextOffset: Int?)

const val TODO_MAX_PAGE_SIZE = 10
const val TODO_MAX_OFFSET = 10_000

/** Metadata for a future audit adapter. No title, notes, source reference or undo snapshot. */
data class TodoChange(
    val action: TodoAction,
    val todoId: String,
    val at: Long,
    val undoToken: String?,
    val recurrenceAdvanced: Boolean = false,
)

sealed interface TodoMutation {
    data class Applied(val todo: Todo, val change: TodoChange) : TodoMutation
    enum class Rejected : TodoMutation { NOT_FOUND, CONFLICT, NO_CHANGE, ALREADY_UNDONE }
}

/** Local persistence boundary for the future todo UI and tools. Timestamps are epoch milliseconds. */
interface TodoRepository {
    fun observeTodos(): Flow<List<Todo>>
    fun observeTrash(): Flow<List<Todo>>
    suspend fun get(id: String, includeDeleted: Boolean = false): Todo?
    suspend fun create(details: TodoDetails): TodoMutation.Applied
    suspend fun update(id: String, expectedVersion: Long, details: TodoDetails): TodoMutation
    suspend fun complete(id: String, expectedVersion: Long): TodoMutation
    suspend fun softDelete(id: String, expectedVersion: Long): TodoMutation
    suspend fun restore(id: String, expectedVersion: Long): TodoMutation
    suspend fun undo(id: String, token: String, expectedVersion: Long? = null): TodoMutation
    suspend fun queryPage(scope: TodoQueryScope, offset: Int, limit: Int): TodoQueryPage
}
