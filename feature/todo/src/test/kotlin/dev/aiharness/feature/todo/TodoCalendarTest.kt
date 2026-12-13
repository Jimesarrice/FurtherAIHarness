package dev.aiharness.feature.todo

import dev.aiharness.core.data.todo.Todo
import dev.aiharness.core.data.todo.TodoDetails
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class TodoCalendarTest {
    @Test
    fun `sections split at local midnight not UTC midnight and keep overdue work visible`() {
        val day = TodoDay(LocalDate.of(2026, 11, 22), ZoneId.of("America/Los_Angeles"))
        val rows = listOf(
            task("no-date"),
            task("tomorrow", "2026-11-23T08:00:00Z"),
            task("last-minute", "2026-11-23T07:59:59Z"),
            task("local-midnight", "2026-11-22T08:00:00Z"),
            task("overdue", "2026-11-22T07:59:59Z"),
            task("completed", "2026-11-22T12:00:00Z", completedAt = 2L),
            task("deleted", "2026-11-22T12:00:00Z", deletedAt = 3L),
            task("completed-then-deleted", completedAt = 4L, deletedAt = 5L),
        )
        fun ids(section: TodoSection) = day.visible(rows, section).map { it.id }
        assertEquals(listOf("overdue", "local-midnight", "last-minute"), ids(TodoSection.TODAY))
        assertEquals(listOf("tomorrow"), ids(TodoSection.PLANNED))
        assertEquals(listOf("overdue", "local-midnight", "last-minute", "tomorrow", "no-date"), ids(TodoSection.OPEN))
        assertEquals(listOf("completed"), ids(TodoSection.DONE))
    }

    @Test
    fun `picker UTC carrier returns same calendar date east and west of UTC`() {
        val date = LocalDate.of(2026, 11, 22)
        val encoded = date.toPickerMillis()
        assertEquals(epoch("2026-11-22T00:00:00Z"), encoded)
        assertEquals(date, pickerLocalDate(encoded))
        assertEquals(epoch("2026-11-22T08:30:00Z"), resolveDeadline(pickerLocalDate(encoded), LocalTime.of(0, 30),
            ZoneId.of("America/Los_Angeles"), null))
        assertEquals(epoch("2026-11-21T15:30:00Z"), resolveDeadline(pickerLocalDate(encoded), LocalTime.of(0, 30),
            ZoneId.of("Asia/Tokyo"), null))
    }

    @Test
    fun `DST gap is rejected and reselecting ambiguous existing time keeps the exact instant`() {
        val zone = ZoneId.of("America/New_York")
        assertNull(resolveDeadline(LocalDate.of(2026, 3, 8), LocalTime.of(2, 30), zone, null))
        val date = LocalDate.of(2026, 11, 1)
        val time = LocalTime.of(1, 30)
        assertEquals(epoch("2026-11-01T05:30:00Z"), resolveDeadline(date, time, zone, null))
        val existing = epoch("2026-11-01T06:30:19.112Z")
        assertEquals(existing, resolveDeadline(date, time, zone, existing))
    }

    private fun task(id: String, due: String? = null, completedAt: Long? = null, deletedAt: Long? = null) =
        Todo(id, TodoDetails(title = id, dueAt = due?.let(::epoch)), 0L, 0L, completedAt, deletedAt, 1L)

    private fun epoch(iso: String): Long = Instant.parse(iso).toEpochMilli()
}
