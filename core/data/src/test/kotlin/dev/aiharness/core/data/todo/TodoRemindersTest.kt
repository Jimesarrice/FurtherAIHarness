package dev.aiharness.core.data.todo

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.todo.TodoMutation.Applied
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TodoRemindersTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val due = 100_000L
    private val epoch = "1:1000"
    private val hour = 3_600_000L

    @Test fun sameInstallCanRecoverAfterProcessRestartButBootAndUpgradeRejectOldTickets(): Unit = runBlocking {
        val name = "reminder-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, AiHarnessDatabase::class.java, name)
            .addMigrations(*AiHarnessDatabase.ALL_MIGRATIONS).build()
        try {
            val initial = withDb(open()) { db, repo, reminders ->
                repo.create(TodoDetails("past", dueAt = 1))
                val active = repo.create(TodoDetails("future", dueAt = due)).todo
                val first = reminders.reconcile(2, epoch, true).future.single()
                assertEquals(active.id, first.todoId)
                assertEquals(first, reminders.reconcile(3, epoch, true).future.single())
                first
            }
            withDb(open()) { _, _, reminders ->
                assertEquals(initial, reminders.reconcile(4, epoch, true).future.single())
                val afterBoot = reminders.reconcile(5, "2:1000", true).future.single()
                assertFalse(initial.token == afterBoot.token)
                val afterUpgrade = reminders.reconcile(6, "2:2000", true).future.single()
                assertFalse(afterBoot.token == afterUpgrade.token)
                assertFalse(reminders.claim(initial, due, "2:2000", true))
                assertFalse(reminders.claim(afterBoot, due, "2:2000", true))
                assertTrue(reminders.reconcile(due + 1, "3:2000", true).future.isEmpty())
                assertFalse(reminders.claim(afterUpgrade, due + hour, "3:2000", true))
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun onlyOneClaimWinsAndLegitimateDelayIsBounded(): Unit = runBlocking {
        fixture { _, repo, reminders ->
            repo.create(TodoDetails("late", dueAt = due))
            val ticket = reminders.reconcile(10, epoch, true).future.single()
            assertFalse(reminders.claim(ticket, due - 1, epoch, true))
            // Foreground sync just after the due time must not consume a normal delayed alarm.
            assertTrue(reminders.reconcile(due + 1, epoch, true).future.isEmpty())
            val wins = List(8) { async { reminders.claim(ticket, due + hour, epoch, true) } }.awaitAll()
            assertEquals(1, wins.count { it })
            repo.create(TodoDetails("expired", dueAt = due + 1000))
            val expired = reminders.reconcile(10, epoch, true).future.single()
            assertFalse(reminders.claim(expired, expired.fireAt + hour + 1, epoch, true))
            assertFalse(reminders.claim(expired, expired.fireAt, epoch, true))
        }
    }

    @Test fun revocationInvalidatesTicketsAndDoesNotReplayMissedDelivery(): Unit = runBlocking {
        fixture { _, repo, reminders ->
            val todo = repo.create(TodoDetails("protected", dueAt = due)).todo
            val first = reminders.reconcile(10, epoch, true).future.single()
            val disabled = reminders.reconcile(20, epoch, false)
            assertEquals(setOf(todo.id), disabled.cancelAlarms)
            assertTrue(disabled.future.isEmpty())
            val reenabled = reminders.reconcile(30, epoch, true).future.single()
            assertFalse(first.token == reenabled.token)
            assertFalse(reminders.claim(first, due, epoch, true))
            assertFalse(reminders.claim(reenabled, due, epoch, false))
            assertTrue(reminders.reconcile(due + 1, epoch, true).future.isEmpty())
            assertFalse(reminders.claim(reenabled, due + 1, epoch, true))
        }
    }

    @Test fun actionsAreOneShotAndTargetOnlyTheirUnchangedTask(): Unit = runBlocking {
        fixture { db, repo, reminders ->
            val a = repo.create(TodoDetails("one", dueAt = due)).todo
            val b = repo.create(TodoDetails("two", dueAt = due)).todo
            val tickets = reminders.reconcile(10, epoch, true).future.associateBy { it.todoId }
            val aTicket = tickets.getValue(a.id)
            val bTicket = tickets.getValue(b.id)
            assertTrue(reminders.claim(aTicket, due, epoch, true))
            assertTrue(reminders.claim(bTicket, due, epoch, true))
            assertTrue(reminders.act(aTicket, TodoReminderAction.SNOOZE, due + 1, epoch))
            assertFalse(reminders.act(aTicket, TodoReminderAction.COMPLETE, due + 1, epoch))
            assertEquals(a, repo.get(a.id))
            assertEquals(due + 1 + hour, reminders.reconcile(due + 1, epoch, true).future.single().fireAt)
            db.openHelper.readableDatabase.query("SELECT id, action FROM todo_changes WHERE action='SNOOZE'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(null, db.todoDao().findUndo(a.id, cursor.getString(0)))
            }
            assertTrue(reminders.act(bTicket, TodoReminderAction.COMPLETE, due + 1, epoch))
            assertFalse(reminders.act(bTicket, TodoReminderAction.COMPLETE, due + 1, epoch))
            assertNotNull(repo.get(b.id)?.completedAt)
            val next = reminders.reconcile(due + 2, epoch, true).future.single()
            assertTrue(reminders.claim(next, next.fireAt, epoch, true))
            repo.update(a.id, a.version, a.details.copy(title = "new title"))
            assertFalse(reminders.act(next, TodoReminderAction.COMPLETE, next.fireAt, epoch))
            assertEquals(setOf(a.id), reminders.reconcile(next.fireAt + 1, epoch, true).cancelNotifications)
        }
    }

    @Test fun discardedCancellationPlanSurvivesReopenUntilItsGenerationIsAcknowledged(): Unit = runBlocking {
        val name = "reminder-cancellation-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, AiHarnessDatabase::class.java, name)
            .addMigrations(*AiHarnessDatabase.ALL_MIGRATIONS).build()
        try {
            val old = withDb(open()) { _, repo, reminders ->
                val original = repo.create(repeating(due)).todo
                val ticket = reminders.reconcile(due - 1, epoch, true).future.single()
                assertTrue(reminders.claim(ticket, due, epoch, true))
                assertIs<Applied>(repo.complete(original.id, original.version))
                val discarded = reminders.reconcile(due, epoch, true)
                assertEquals(TodoReminderCancellation(ticket.todoId, ticket.token), discarded.invalidatedCancellations.single())
                assertTrue(discarded.future.isEmpty())
                ticket
            }
            withDb(open()) { db, repo, reminders ->
                val retry = reminders.reconcile(due, epoch, true)
                val request = retry.invalidatedCancellations.single()
                assertEquals(TodoReminderCancellation(old.todoId, old.token), request)
                assertTrue(retry.future.isEmpty())
                assertEquals(old, db.todoReminderDao().byId(old.todoId)?.ticket())
                assertFalse(reminders.act(old, TodoReminderAction.COMPLETE, due, epoch))
                assertFalse(reminders.acknowledgeCancellation(request.copy(token = UUID.randomUUID().toString())))
                assertEquals(retry, reminders.reconcile(due, epoch, true))
                assertTrue(reminders.acknowledgeCancellation(request))
                assertFalse(reminders.acknowledgeCancellation(request))

                val latest = assertNotNull(repo.get(old.todoId))
                val edited = assertIs<Applied>(repo.update(latest.id, latest.version,
                    latest.details.copy(dueAt = due + 25 * hour))).todo
                val fresh = reminders.reconcile(due, epoch, true).future.single()
                assertEquals(edited.details.dueAt, fresh.fireAt)
                assertFalse(old.token == fresh.token)
                assertFalse(reminders.acknowledgeCancellation(request))
                assertFalse(reminders.acknowledgeCancellation(request.copy(token = fresh.token))) // Still pending.
                assertEquals(fresh, reminders.reconcile(due, epoch, true).future.single())

                assertIs<Applied>(repo.softDelete(edited.id, edited.version))
                assertFalse(reminders.acknowledgeCancellation(request)) // Same ID and state, different token.
                val deleted = reminders.reconcile(due, epoch, true)
                assertEquals(request.copy(token = fresh.token), deleted.invalidatedCancellations.single())
                assertTrue(deleted.future.isEmpty())
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun advanceAndImmediateUndoInvalidateTheOldFutureTicketBeforeReconciliation(): Unit = runBlocking {
        fixture { db, repo, reminders ->
            val deadline = due + hour
            val original = repo.create(repeating(deadline)).todo
            val stale = reminders.reconcile(due, epoch, true).future.single()
            val advanced = assertIs<Applied>(repo.complete(original.id, original.version))
            val restored = assertIs<Applied>(repo.undo(original.id, assertNotNull(advanced.change.undoToken))).todo
            assertEquals(original.details, restored.details)
            assertEquals(stale, db.todoReminderDao().byId(original.id)?.ticket()) // Keep the marker; don't reuse it.
            assertFalse(reminders.claim(stale, deadline, epoch, true))
            val plan = reminders.reconcile(due + 1, epoch, true)
            val request = plan.invalidatedCancellations.single()
            assertEquals(TodoReminderCancellation(stale.todoId, stale.token), request)
            assertTrue(plan.future.isEmpty())
            assertTrue(reminders.acknowledgeCancellation(request))
            val fresh = reminders.reconcile(due + 1, epoch, true).future.single()
            assertEquals(deadline, fresh.fireAt)
            assertFalse(stale.token == fresh.token)
            assertTrue(reminders.claim(fresh, deadline, epoch, true))
        }
    }

    @Test fun undoOfAnOverdueAdvanceDoesNotRestoreTheOldSnoozeOrReplayTheDeadline(): Unit = runBlocking {
        fixture { _, repo, reminders ->
            val original = repo.create(repeating(due)).todo
            val first = reminders.reconcile(due - 1, epoch, true).future.single()
            assertTrue(reminders.claim(first, due, epoch, true))
            assertTrue(reminders.act(first, TodoReminderAction.SNOOZE, due, epoch))
            assertEquals(original, repo.get(original.id)) // Snooze only moves the reminder's fireAt.
            val snoozed = reminders.reconcile(due, epoch, true).future.single()
            val advanced = assertIs<Applied>(repo.complete(original.id, original.version))
            repo.undo(original.id, assertNotNull(advanced.change.undoToken))
            assertFalse(reminders.claim(snoozed, snoozed.fireAt, epoch, true))
            val plan = reminders.reconcile(due + 1, epoch, true)
            assertEquals(TodoReminderCancellation(snoozed.todoId, snoozed.token), plan.invalidatedCancellations.single())
            assertTrue(plan.future.isEmpty())
            assertTrue(reminders.acknowledgeCancellation(plan.invalidatedCancellations.single()))
            assertTrue(reminders.reconcile(due + 1, epoch, true).future.isEmpty())
            assertFalse(reminders.claim(snoozed, snoozed.fireAt, epoch, true))
            assertEquals(original.details, repo.get(original.id)?.details)
        }
    }

    @Test fun notificationCompletionKeepsInvalidationUntilAcknowledgment(): Unit = runBlocking {
        fixture { db, repo, reminders ->
            val original = repo.create(repeating(due)).todo
            val ticket = reminders.reconcile(due - 1, epoch, true).future.single()
            assertTrue(reminders.claim(ticket, due, epoch, true))
            assertTrue(reminders.act(ticket, TodoReminderAction.COMPLETE, due, epoch))
            assertFalse(reminders.act(ticket, TodoReminderAction.SNOOZE, due, epoch))
            val advanced = assertNotNull(repo.get(original.id))
            assertNull(advanced.completedAt)
            assertEquals(due + 24 * hour, advanced.details.dueAt)
            assertEquals(original.details.recurrenceAnchor, advanced.details.recurrenceAnchor)
            assertEquals(ticket, db.todoReminderDao().byId(original.id)?.ticket())
            val plan = reminders.reconcile(due, epoch, true)
            val request = plan.invalidatedCancellations.single()
            assertEquals(TodoReminderCancellation(ticket.todoId, ticket.token), request)
            assertTrue(plan.future.isEmpty())
            assertTrue(reminders.acknowledgeCancellation(request))
            assertEquals(advanced.details.dueAt, reminders.reconcile(due, epoch, true).future.single().fireAt)
        }
    }

    @Test fun restoredSeriesRegistersFutureDeadlineButDoesNotReplayOverdueDeadline(): Unit = runBlocking {
        fixture { db, repo, reminders ->
            val original = repo.create(repeating(due)).todo
            val first = reminders.reconcile(due - 10, epoch, true).future.single()
            val deleted = assertIs<Applied>(repo.softDelete(original.id, original.version)).todo
            val plan = reminders.reconcile(due - 9, epoch, true)
            val request = plan.invalidatedCancellations.single()
            assertEquals(TodoReminderCancellation(first.todoId, first.token), request)
            assertTrue(plan.future.isEmpty())
            assertEquals(plan, reminders.reconcile(due - 9, epoch, true))
            assertTrue(reminders.acknowledgeCancellation(request))
            val afterCancel = reminders.reconcile(due - 9, epoch, true)
            assertTrue(afterCancel.future.isEmpty())
            assertTrue(afterCancel.invalidatedCancellations.isEmpty())
            assertNull(db.todoReminderDao().byId(original.id))

            val restored = assertIs<Applied>(repo.restore(original.id, deleted.version)).todo
            val second = reminders.reconcile(due - 8, epoch, true).future.single()
            assertFalse(first.token == second.token)
            val deletedAgain = assertIs<Applied>(repo.softDelete(original.id, restored.version)).todo
            repo.restore(original.id, deletedAgain.version)
            assertFalse(reminders.claim(second, due + 1, epoch, true))
            val overdue = reminders.reconcile(due + 1, epoch, true)
            assertEquals(TodoReminderCancellation(second.todoId, second.token), overdue.invalidatedCancellations.single())
            assertTrue(reminders.acknowledgeCancellation(overdue.invalidatedCancellations.single()))
            assertTrue(reminders.reconcile(due + 1, epoch, true).future.isEmpty())
        }
    }

    @Test fun completedSeriesRetainsCancellationUntilAcknowledged(): Unit = runBlocking {
        fixture { db, repo, reminders ->
            val lastDue = Instant.parse("9999-12-31T12:00:00Z").toEpochMilli()
            val original = repo.create(repeating(lastDue)).todo
            val ticket = reminders.reconcile(lastDue - 1, epoch, true).future.single()
            assertTrue(reminders.claim(ticket, lastDue, epoch, true))
            val completed = assertIs<Applied>(repo.complete(original.id, original.version)).todo
            assertNotNull(completed.completedAt)
            val plan = reminders.reconcile(lastDue, epoch, true)
            val request = plan.invalidatedCancellations.single()
            assertEquals(TodoReminderCancellation(ticket.todoId, ticket.token), request)
            assertTrue(plan.future.isEmpty())
            assertEquals(plan, reminders.reconcile(lastDue, epoch, true))
            assertTrue(reminders.acknowledgeCancellation(request))
            assertTrue(reminders.reconcile(lastDue, epoch, true).future.isEmpty())
            assertNull(db.todoReminderDao().byId(original.id))
        }
    }

    private fun repeating(at: Long) = TodoDetails(
        "recurring test task", dueAt = at, recurrenceRule = "FREQ=DAILY", recurrenceAnchor = TodoRecurrenceAnchor(at, "UTC"),
    )

    private suspend fun fixture(block: suspend (AiHarnessDatabase, TodoRepository, TodoReminders) -> Unit) =
        withDb(Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build(), block)

    private suspend fun <T> withDb(
        db: AiHarnessDatabase, block: suspend (AiHarnessDatabase, TodoRepository, TodoReminders) -> T,
    ): T = try {
        val repo = RoomTodoRepository(db) { due }
        block(db, repo, TodoReminders(db, repo))
    } finally { db.close() }
}
