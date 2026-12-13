package dev.aiharness.core.engine

/** Reserved host names, shared with the session recovery layer. */
object TodoToolNames {
    const val CREATE = "todo_create"
    const val QUERY = "todo_query"
    const val UPDATE = "todo_update"
    const val COMPLETE = "todo_complete"
    const val DELETE = "todo_delete"
    const val UNDO = "todo_undo"
    val writes: Set<String> = setOf(CREATE, UPDATE, COMPLETE, DELETE, UNDO)
    val all: Set<String> = writes + QUERY
}
