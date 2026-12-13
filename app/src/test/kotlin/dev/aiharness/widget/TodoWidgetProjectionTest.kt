package dev.aiharness.widget

import dev.aiharness.core.data.todo.Todo
import dev.aiharness.core.data.todo.TodoDetails
import dev.aiharness.core.data.todo.TodoPriority
import dev.aiharness.core.data.todo.TodoRecurrenceAnchor
import dev.aiharness.core.data.todo.TodoSource
import dev.aiharness.core.data.todo.TodoSubtask
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TodoWidgetProjectionTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val date = LocalDate.of(2026, 3, 8) // DST spring-forward: this local day is 23 hours.
    private val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
    private val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    @Test fun `today uses local date boundaries and sorts overdue then earliest deadline and newer creation`() {
        val rows = projectTodayTodos(
            listOf(
                todo("today-older", start, created = 1),
                todo("tomorrow", end),
                todo("today-newer", start, created = 2),
                todo("overdue", start - 1),
            ), date, zone,
        )
        assertEquals(
            listOf(
                TodoWidgetItem("overdue", start - 1, overdue = true),
                TodoWidgetItem("today-newer", start, overdue = false),
                TodoWidgetItem("today-older", start, overdue = false),
            ), rows,
        )
        assertEquals(
            listOf(TodoWidgetItem("last-millisecond", end - 1, overdue = false)),
            projectTodayTodos(listOf(todo("tomorrow", end), todo("last-millisecond", end - 1)), date, zone),
        )
    }

    @Test fun `does not show completed trash future and unscheduled todos`() {
        val rows = projectTodayTodos(
            listOf(todo("completed", start, completed = true), todo("trash", start, deleted = true),
                todo("no-deadline", null), todo("future", end)), date, zone,
        )
        assertTrue(rows.isEmpty())
    }

    @Test fun `limits the desktop payload to a fixed number of summaries with bounded titles`() {
        val prefix = "x".repeat(TODO_WIDGET_MAX_TITLE_LENGTH - 2)
        val secret = todo("identifier", start).copy(details = TodoDetails(
            title = "\n$prefix🙂extra\t",
            note = "private-note",
            dueAt = start,
            priority = TodoPriority.HIGH,
            tags = listOf("private-tag"),
            source = TodoSource.MEETING,
            sourceRef = "private://source",
            subtasks = listOf(TodoSubtask("private-subtask")),
            recurrenceRule = "FREQ=DAILY",
            recurrenceAnchor = TodoRecurrenceAnchor(start, zone.id),
        ))
        val rows = projectTodayTodos(
            (1..10).map { todo("task-$it", start + it) }.reversed() + secret, date, zone,
        )
        assertEquals(TODO_WIDGET_MAX_ROWS, rows.size)
        assertEquals(listOf("$prefix…", "task-1", "task-2"), rows.map { it.title })
        assertEquals(TodoWidgetItem("$prefix…", start, overdue = false), rows.first())
        assertFalse(rows.toString().contains("private"))
        assertFalse(rows.toString().contains("identifier"))
    }

    @Test fun `empty reads and failed reads are distinct and failures never carry error text`() = runTest {
        assertEquals(TodoWidgetState.Loaded(emptyList(), zone), loadTodoWidget(zone, date) { emptyList() })
        assertEquals(TodoWidgetState.Unavailable, loadTodoWidget(zone, date) { throw SecurityException("private") })
        assertEquals(TodoWidgetState.Unavailable, loadTodoWidget(zone, date) { awaitCancellation() })
    }

    private fun todo(
        title: String,
        dueAt: Long?,
        created: Long = 0,
        completed: Boolean = false,
        deleted: Boolean = false,
    ) = Todo(
        id = title,
        details = TodoDetails(title = title, dueAt = dueAt),
        createdAt = created,
        updatedAt = created,
        completedAt = created.takeIf { completed },
        deletedAt = created.takeIf { deleted },
        version = 1,
    )
}
