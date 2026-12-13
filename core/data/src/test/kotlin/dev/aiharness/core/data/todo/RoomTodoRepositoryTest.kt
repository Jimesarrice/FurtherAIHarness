package dev.aiharness.core.data.todo

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.todo.TodoMutation.Applied
import dev.aiharness.core.data.todo.TodoMutation.Rejected
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomTodoRepositoryTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private var time = 100L
    private fun repository(db: AiHarnessDatabase) = RoomTodoRepository(db) { time++ }
    private fun inMemory() = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
    private fun open(name: String) = Room.databaseBuilder(context, AiHarnessDatabase::class.java, name)
        .addMigrations(*AiHarnessDatabase.ALL_MIGRATIONS).build()

    private suspend fun <T> AiHarnessDatabase.use(block: suspend (AiHarnessDatabase) -> T): T =
        try { block(this) } finally { close() }

    @Test fun journalAndStructuredDetailsSurviveReopen(): Unit = runBlocking {
        val name = "todo-reopen-${UUID.randomUUID()}.db"
        val original = TodoDetails("提交报告", "仅用于测试的正文", 12345L, TodoPriority.HIGH,
            listOf("会议", "Q4"), TodoSource.MEETING, "meeting-fixture",
            listOf(TodoSubtask("复核", completed = true)), "FREQ=WEEKLY;BYDAY=MO")
        try {
            val (initial, edited) = open(name).use { db ->
                val repo = repository(db)
                val initial = repo.create(original).todo
                val edited = assertIs<Applied>(repo.update(initial.id, initial.version, original.copy(title = "修改后的标题")))
                initial to edited
            }
            open(name).use { db ->
                val repo = repository(db)
                assertEquals(edited.todo, repo.get(initial.id))
                val token = assertNotNull(edited.change.undoToken)
                val reverted = assertIs<Applied>(repo.undo(initial.id, token))
                assertEquals(TodoAction.UNDO, reverted.change.action)
                assertNull(reverted.change.undoToken)
                assertEquals(initial.version + 2, reverted.todo.version)
                assertEquals(initial.createdAt, reverted.todo.createdAt)
                assertEquals(original, reverted.todo.details)
                assertEquals(Rejected.ALREADY_UNDONE, repo.undo(initial.id, token))
                assertNull(db.todoDao().findUndo(initial.id, token)?.beforeJson)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun completedItemsCanBeTrashedRestoredAndUndoneWithoutRewindingVersions(): Unit = runBlocking {
        inMemory().use { db ->
            val repo = repository(db)
            val created = repo.create(TodoDetails("  task  "))
            val id = created.todo.id
            assertEquals("task", created.todo.details.title)
            assertEquals(Rejected.NO_CHANGE, repo.update(id, created.todo.version, TodoDetails("task")))
            assertEquals(Rejected.NO_CHANGE, repo.restore(id, created.todo.version))
            val completed = assertIs<Applied>(repo.complete(id, created.todo.version)).todo
            assertNotNull(completed.completedAt)
            assertEquals(Rejected.NO_CHANGE, repo.complete(id, completed.version))
            val deleted = assertIs<Applied>(repo.softDelete(id, completed.version)).todo
            assertEquals(emptyList(), repo.observeTodos().first())
            assertEquals(listOf(deleted), repo.observeTrash().first())
            assertNull(repo.get(id))
            assertEquals(deleted, repo.get(id, includeDeleted = true))
            val restored = assertIs<Applied>(repo.restore(id, deleted.version))
            assertEquals(completed.completedAt, restored.todo.completedAt)
            assertNull(restored.todo.deletedAt)
            assertEquals(listOf(restored.todo), repo.observeTodos().first())
            val reverted = assertIs<Applied>(repo.undo(id, assertNotNull(restored.change.undoToken))).todo
            assertEquals(restored.todo.version + 1, reverted.version)
            assertEquals(deleted.deletedAt, reverted.deletedAt)
            assertEquals(listOf(reverted), repo.observeTrash().first())
        }
    }

    @Test fun versionedTrashRestoreRejoinsReminderCandidatesWithFreshTicket(): Unit = runBlocking {
        inMemory().use { db ->
            val repo = repository(db)
            val reminders = TodoReminders(db, repo)
            val task = repo.create(TodoDetails("Fixture reminder", dueAt = 120_000L)).todo
            val scheduled = reminders.reconcile(100L, "fixture", enabled = true).future.single()
            val removed = assertIs<Applied>(repo.softDelete(task.id, task.version)).todo
            assertEquals(listOf(removed), repo.observeTrash().first())
            val deletion = reminders.reconcile(102L, "fixture", enabled = true)
            assertEquals(emptyList(), deletion.future)
            assertEquals(setOf(task.id), deletion.cancelAlarms)
            assertEquals(setOf(task.id), deletion.cancelNotifications)
            assertNull(db.todoReminderDao().byId(task.id)) // Single-deadline tasks use normal cancellation, not the recurring invalidation handshake.
            assertEquals(Rejected.CONFLICT, repo.restore(task.id, task.version))
            assertEquals(emptyList(), reminders.reconcile(103L, "fixture", enabled = true).future)
            assertIs<Applied>(repo.restore(task.id, removed.version))
            assertEquals(emptyList(), repo.observeTrash().first())
            val restored = reminders.reconcile(104L, "fixture", enabled = true).future.single()
            assertEquals(task.id, restored.todoId)
            assertEquals(scheduled.fireAt, restored.fireAt)
            kotlin.test.assertNotEquals(scheduled.token, restored.token)
        }
    }

    @Test fun staleVersionsAndWrongTokensNeverChangeTheTask(): Unit = runBlocking {
        inMemory().use { db ->
            val repo = repository(db)
            val a = repo.create(TodoDetails("A"))
            val b = repo.create(TodoDetails("B"))
            val token = assertNotNull(a.change.undoToken)
            assertEquals(Rejected.NOT_FOUND, repo.undo(b.todo.id, token))
            assertEquals(Rejected.NOT_FOUND, repo.undo(a.todo.id, "unknown"))
            val update = assertIs<Applied>(repo.update(a.todo.id, a.todo.version, TodoDetails("Changed")))
            assertEquals(Rejected.CONFLICT, repo.softDelete(a.todo.id, a.todo.version))
            assertEquals(Rejected.CONFLICT, repo.undo(a.todo.id, token))
            assertEquals(update.todo, repo.get(a.todo.id))
            val freshToken = assertNotNull(b.change.undoToken)
            val revertedCreation = assertIs<Applied>(repo.undo(b.todo.id, freshToken)).todo
            assertNotNull(revertedCreation.deletedAt)
            assertEquals(b.todo.version + 1, revertedCreation.version)
            assertEquals(revertedCreation, repo.get(b.todo.id, includeDeleted = true))
            assertEquals(Rejected.ALREADY_UNDONE, repo.undo(b.todo.id, freshToken))
            assertFailsWith<IllegalArgumentException> { repo.create(TodoDetails("  ")) }
        }
    }

    @Test fun queryPagesAreBoundedAndScopesDoNotOverlap(): Unit = runBlocking {
        inMemory().use { db ->
            val repo = repository(db)
            val unscheduled = repo.create(TodoDetails("no date")).todo
            val later = repo.create(TodoDetails("later", dueAt = 20)).todo
            val earlier = repo.create(TodoDetails("earlier", dueAt = 10)).todo
            val done = repo.create(TodoDetails("done", dueAt = 1)).todo
            val trash = repo.create(TodoDetails("trash", dueAt = 1)).todo
            assertIs<Applied>(repo.complete(done.id, done.version))
            val deletion = assertIs<Applied>(repo.softDelete(trash.id, trash.version))
            val first = repo.queryPage(TodoQueryScope.OPEN, 0, 2)
            assertEquals(listOf(earlier, later), first.items)
            assertEquals(2, first.nextOffset)
            val second = repo.queryPage(TodoQueryScope.OPEN, first.nextOffset!!, 2)
            assertEquals(listOf(unscheduled), second.items)
            assertNull(second.nextOffset)
            assertEquals(listOf(done.id), repo.queryPage(TodoQueryScope.COMPLETED, 0, 1).items.map { it.id })
            assertEquals(listOf(deletion.todo), repo.queryPage(TodoQueryScope.TRASH, 0, 1).items)
            assertFailsWith<IllegalArgumentException> { repo.queryPage(TodoQueryScope.OPEN, 0, TODO_MAX_PAGE_SIZE + 1) }
            assertFailsWith<IllegalArgumentException> { repo.queryPage(TodoQueryScope.OPEN, TODO_MAX_OFFSET + 1, 1) }
            assertEquals(Rejected.CONFLICT, repo.undo(trash.id, assertNotNull(deletion.change.undoToken), trash.version))
            assertEquals(deletion.todo, repo.get(trash.id, includeDeleted = true))
        }
    }

    @Test fun missingAnchorLeavesLegacyRuleInertAcrossEditAndUndo(): Unit = runBlocking {
        inMemory().use { db ->
            val repo = repository(db)
            val original = TodoDetails("legacy", dueAt = 10000, recurrenceRule = "FREQ=DAILY")
            val created = repo.create(original).todo
            val edited = assertIs<Applied>(repo.update(created.id, created.version, original.copy(dueAt = null))).todo
            assertEquals(original.copy(dueAt = null), edited.details)
            val completed = assertIs<Applied>(repo.complete(created.id, edited.version))
            assertNotNull(completed.todo.completedAt)
            assertEquals(false, completed.change.recurrenceAdvanced)
            val restored = assertIs<Applied>(repo.undo(created.id, assertNotNull(completed.change.undoToken))).todo
            assertNull(restored.completedAt)
            assertEquals(edited.details, restored.details)
        }
    }

    @Test fun recurrenceSurvivesReopenAndAdvancesAcrossDstWithoutReplacingTheAnchor(): Unit = runBlocking {
        val name = "todo-series-${UUID.randomUUID()}.db"
        time = timestamp("2026-03-06T19:00:00Z")
        val due = timestamp("2026-03-07T14:30:00Z") // 09:30 in New York
        val original = TodoDetails("daily", note = "synth", dueAt = due, tags = listOf("fixture"),
            subtasks = listOf(TodoSubtask("first", completed = true)), recurrenceRule = "FREQ=DAILY",
            recurrenceAnchor = TodoRecurrenceAnchor(due, "America/New_York"))
        try {
            val created = open(name).use { db -> repository(db).create(original).todo }
            open(name).use { db ->
                val repo = repository(db)
                assertEquals(original, repo.get(created.id)?.details)
                val advanced = assertIs<Applied>(repo.complete(created.id, created.version))
                assertEquals(true, advanced.change.recurrenceAdvanced)
                assertEquals(created.id, advanced.todo.id)
                assertEquals(created.createdAt, advanced.todo.createdAt)
                assertNull(advanced.todo.completedAt)
                assertEquals(original.copy(dueAt = timestamp("2026-03-08T13:30:00Z")), advanced.todo.details)
                assertEquals(Rejected.CONFLICT, repo.complete(created.id, created.version))
                val token = assertNotNull(advanced.change.undoToken)
                val reverted = assertIs<Applied>(repo.undo(created.id, token, advanced.todo.version)).todo
                assertEquals(original, reverted.details)
                assertEquals(created.version + 2, reverted.version)
                assertEquals(Rejected.ALREADY_UNDONE, repo.undo(created.id, token))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun overdueMonthlyCompletionSkipsInvalidMonthsAndAllMissedOccurrences(): Unit = runBlocking {
        inMemory().use { db ->
            time = timestamp("2026-05-31T09:00:00Z") - 1 // After create, complete lands exactly on the May occurrence.
            val repo = repository(db)
            val due = timestamp("2026-01-31T09:00:00Z")
            val original = repo.create(TodoDetails("month end", dueAt = due, recurrenceRule = "FREQ=MONTHLY",
                recurrenceAnchor = TodoRecurrenceAnchor(due, "UTC"))).todo
            val advanced = assertIs<Applied>(repo.complete(original.id, original.version)).todo
            assertEquals(timestamp("2026-07-31T09:00:00Z"), advanced.details.dueAt)
            assertEquals(original.details.recurrenceAnchor, advanced.details.recurrenceAnchor)
            assertNull(advanced.completedAt)
            assertEquals(listOf(advanced), repo.queryPage(TodoQueryScope.OPEN, 0, 10).items)
        }
    }

    @Test fun movingDeadlineOrChangingRuleReanchorsInSavedZoneAndClearingStopsSeries(): Unit = runBlocking {
        inMemory().use { db ->
            val repo = repository(db)
            val due = timestamp("2026-04-06T13:00:00Z")
            val initial = repo.create(TodoDetails("specific weekdays", dueAt = due, recurrenceRule = "FREQ=WEEKLY;BYDAY=MO,WE",
                recurrenceAnchor = TodoRecurrenceAnchor(due, "America/New_York"))).todo
            val advanced = assertIs<Applied>(repo.complete(initial.id, initial.version)).todo
            assertEquals(timestamp("2026-04-08T13:00:00Z"), advanced.details.dueAt)
            val noted = assertIs<Applied>(repo.update(initial.id, advanced.version, advanced.details.copy(note = "edited"))).todo
            assertEquals(initial.details.recurrenceAnchor, noted.details.recurrenceAnchor)
            assertEquals(Rejected.NO_CHANGE, repo.update(initial.id, noted.version, noted.details))
            val moved = timestamp("2026-04-13T13:00:00Z")
            val changed = assertIs<Applied>(repo.update(initial.id, noted.version, noted.details.copy(dueAt = moved,
                recurrenceAnchor = TodoRecurrenceAnchor(moved, "UTC")))).todo
            assertEquals(TodoRecurrenceAnchor(moved, "America/New_York"), changed.details.recurrenceAnchor)
            assertEquals(initial.details.recurrenceRule, changed.details.recurrenceRule)
            assertFailsWith<TodoRecurrenceValidationException> {
                repo.update(initial.id, changed.version, changed.details.copy(dueAt = timestamp("2026-04-14T13:00:00Z")))
            }
            val next = assertIs<Applied>(repo.complete(initial.id, changed.version)).todo
            val newRule = assertIs<Applied>(repo.update(initial.id, next.version, next.details.copy(recurrenceRule = "FREQ=DAILY"))).todo
            assertEquals(TodoRecurrenceAnchor(assertNotNull(next.details.dueAt), "America/New_York"), newRule.details.recurrenceAnchor)
            val cleared = assertIs<Applied>(repo.update(initial.id, newRule.version, newRule.details.copy(dueAt = null))).todo
            assertNull(cleared.details.recurrenceAnchor)
            assertNull(cleared.details.recurrenceRule)
        }
    }

    @Test fun activeRulesValidateButAValidFinalAnchorCanCompleteNormally(): Unit = runBlocking {
        inMemory().use { db ->
            val repo = repository(db)
            val last = timestamp("9999-12-31T09:00:00Z")
            val base = TodoDetails("last possible day", dueAt = last, recurrenceRule = "FREQ=DAILY",
                recurrenceAnchor = TodoRecurrenceAnchor(last, "UTC"))
            for (bad in listOf(base.copy(dueAt = null), base.copy(recurrenceRule = "FREQ=DAILY;INTERVAL=367"),
                base.copy(recurrenceAnchor = TodoRecurrenceAnchor(last - 1, "UTC")),
                base.copy(recurrenceAnchor = TodoRecurrenceAnchor(last, "Not/AZone")),
                base.copy(dueAt = Long.MAX_VALUE, recurrenceAnchor = TodoRecurrenceAnchor(Long.MAX_VALUE, "UTC")))) {
                assertFailsWith<TodoRecurrenceValidationException> { repo.create(bad) }
            }
            val lastTodo = repo.create(base).todo
            val completed = assertIs<Applied>(repo.complete(lastTodo.id, lastTodo.version))
            assertEquals(false, completed.change.recurrenceAdvanced)
            assertNotNull(completed.todo.completedAt)
            assertEquals(base, completed.todo.details)
        }
    }

    @Test fun recurringCompletionAndItsReminderInvalidationRollBackTogether(): Unit = runBlocking {
        inMemory().use { db ->
            val repo = repository(db)
            val reminders = TodoReminders(db, repo)
            val original = repo.create(TodoDetails("series", dueAt = 10000, recurrenceRule = "FREQ=DAILY",
                recurrenceAnchor = TodoRecurrenceAnchor(10000, "UTC"))).todo
            val ticket = reminders.reconcile(time, "fixture", true).future.single()
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_todo_change BEFORE INSERT ON todo_changes BEGIN SELECT RAISE(ABORT, 'fixture journal failure'); END")
            assertFails { repo.complete(original.id, original.version) }
            assertEquals(original, repo.get(original.id))
            assertEquals(ticket, reminders.reconcile(time, "fixture", true).future.single())
        }
    }

    private fun timestamp(iso: String): Long = Instant.parse(iso).toEpochMilli()

    @Test fun journalFailureRollsBackTaskAndTokenChanges(): Unit = runBlocking {
        inMemory().use { db ->
            val repo = repository(db)
            val created = repo.create(TodoDetails("Initial"))
            val id = created.todo.id
            val token = assertNotNull(created.change.undoToken)
            val sqlite = db.openHelper.writableDatabase
            sqlite.execSQL("CREATE TRIGGER fail_todo_change BEFORE INSERT ON todo_changes BEGIN SELECT RAISE(ABORT, 'fixture journal failure'); END")
            assertFails { repo.create(TodoDetails("Should not exist")) }
            assertFails { repo.update(id, created.todo.version, TodoDetails("Should not stick")) }
            assertFails { repo.undo(id, token) }
            assertEquals(listOf(created.todo), repo.observeTodos().first())
            assertEquals(emptyList(), repo.observeTrash().first())
            assertNull(assertNotNull(db.todoDao().findUndo(id, token)).consumedAt)
            sqlite.execSQL("DROP TRIGGER fail_todo_change")
            assertIs<Applied>(repo.undo(id, token))
            assertNull(repo.get(id))
            Unit
        }
    }
}
