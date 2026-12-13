package dev.aiharness.feature.todo

import dev.aiharness.core.data.todo.Todo
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

internal enum class TodoSection { TODAY, PLANNED, OPEN, DONE }

internal data class TodoDay(val date: LocalDate, val zone: ZoneId) {
    fun dateOf(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()

    fun visible(todos: List<Todo>, section: TodoSection): List<Todo> {
        val active = todos.filter { it.deletedAt == null }
        if (section == TodoSection.DONE) {
            return active.filter { it.completedAt != null }.sortedByDescending { it.completedAt }
        }
        return active.filter { todo ->
            if (todo.completedAt != null) return@filter false
            val due = todo.details.dueAt?.let(::dateOf)
            when (section) {
                TodoSection.TODAY -> due != null && due <= date
                TodoSection.PLANNED -> due != null && due > date
                TodoSection.OPEN -> true
                TodoSection.DONE -> false
            }
        }.sortedWith(compareBy<Todo, Long?>(nullsLast()) { it.details.dueAt }.thenByDescending { it.createdAt })
    }

    companion object {
        fun current(): TodoDay = ZoneId.systemDefault().let { TodoDay(LocalDate.now(it), it) }
    }
}

// Material3 DatePicker uses UTC midnight to encode a calendar date, not a local deadline instant.
internal fun LocalDate.toPickerMillis(): Long = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

internal fun pickerLocalDate(millis: Long): LocalDate =
    Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).toLocalDate()

/** Returns null for skipped wall-clock times; keeps the existing offset during an overlap when possible. */
internal fun resolveDeadline(date: LocalDate, time: LocalTime, zone: ZoneId, previous: Long?): Long? {
    val local = date.atTime(time)
    val original = previous?.let { Instant.ofEpochMilli(it).atZone(zone) }
    if (original?.toLocalDateTime()?.truncatedTo(ChronoUnit.MINUTES) == local.truncatedTo(ChronoUnit.MINUTES)) {
        return previous
    }
    val offsets = zone.rules.getValidOffsets(local)
    val offset = original?.offset?.takeIf { it in offsets } ?: offsets.firstOrNull() ?: return null
    return local.toInstant(offset).toEpochMilli()
}
