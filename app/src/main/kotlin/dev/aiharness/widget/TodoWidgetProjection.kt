package dev.aiharness.widget

import dev.aiharness.core.data.todo.Todo
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal data class TodoWidgetItem(val title: String, val dueAt: Long, val overdue: Boolean)

internal const val TODO_WIDGET_MAX_ROWS = 3
internal const val TODO_WIDGET_MAX_TITLE_LENGTH = 80
private val titleWhitespace = Regex("[\\s\\p{Z}\\p{Cc}]+")

/** Mirrors the internal feature:todo TodoDay.TODAY rules without widening its module API. */
internal fun projectTodayTodos(todos: List<Todo>, date: LocalDate, zone: ZoneId): List<TodoWidgetItem> {
    fun localDate(millis: Long) = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
    return todos.asSequence()
        .filter { todo ->
            val dueAt = todo.details.dueAt
            todo.deletedAt == null && todo.completedAt == null && dueAt != null && localDate(dueAt) <= date
        }
        .sortedWith(compareBy<Todo> { it.details.dueAt }.thenByDescending { it.createdAt }.thenBy { it.id })
        .take(TODO_WIDGET_MAX_ROWS)
        .map { todo ->
            val dueAt = checkNotNull(todo.details.dueAt)
            TodoWidgetItem(widgetTitle(todo.details.title), dueAt, localDate(dueAt) < date)
        }
        .toList()
}

private fun widgetTitle(value: String): String {
    val normalized = value.replace(titleWhitespace, " ").trim()
    if (normalized.length <= TODO_WIDGET_MAX_TITLE_LENGTH) return normalized
    val prefix = normalized.take(TODO_WIDGET_MAX_TITLE_LENGTH - 1)
    val safePrefix = if (prefix.last().isHighSurrogate()) prefix.dropLast(1) else prefix
    return safePrefix.trimEnd() + '…'
}
