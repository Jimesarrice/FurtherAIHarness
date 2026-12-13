package dev.aiharness.feature.workspace

import dev.aiharness.core.data.todo.Todo
import dev.aiharness.core.data.todo.TodoAction
import dev.aiharness.core.data.todo.TodoChange
import dev.aiharness.core.data.todo.TodoDetails
import dev.aiharness.core.data.todo.TodoMutation
import dev.aiharness.core.data.todo.TodoQueryPage
import dev.aiharness.core.data.todo.TodoQueryScope
import dev.aiharness.core.data.todo.TodoRepository
import kotlinx.coroutines.flow.Flow

/** No Room, files, reminders or user tasks. Unexpected repository access fails closed. */
internal class FakeMeetingTodoRepository : TodoRepository {
    val calls = mutableListOf<TodoDetails>()
    var createResult: suspend (TodoDetails) -> TodoMutation.Applied = { applied(it) }
    var otherCalls = 0
    override suspend fun create(details: TodoDetails): TodoMutation.Applied {
        calls += details
        return createResult(details)
    }
    fun applied(details: TodoDetails) = TodoMutation.Applied(
        Todo("synthetic-todo-${calls.size}", details, 1, 1, null, null, 1),
        TodoChange(TodoAction.CREATE, "synthetic-todo-${calls.size}", 1, "synthetic-undo-token"),
    )
    private fun unexpected(): Nothing { otherCalls++; error("Unexpected fake repository operation") }
    override fun observeTodos(): Flow<List<Todo>> = unexpected()
    override fun observeTrash(): Flow<List<Todo>> = unexpected()
    override suspend fun get(id: String, includeDeleted: Boolean): Todo? = unexpected()
    override suspend fun update(id: String, expectedVersion: Long, details: TodoDetails): TodoMutation = unexpected()
    override suspend fun complete(id: String, expectedVersion: Long): TodoMutation = unexpected()
    override suspend fun softDelete(id: String, expectedVersion: Long): TodoMutation = unexpected()
    override suspend fun restore(id: String, expectedVersion: Long): TodoMutation = unexpected()
    override suspend fun undo(id: String, token: String, expectedVersion: Long?): TodoMutation = unexpected()
    override suspend fun queryPage(scope: TodoQueryScope, offset: Int, limit: Int): TodoQueryPage = unexpected()
}
