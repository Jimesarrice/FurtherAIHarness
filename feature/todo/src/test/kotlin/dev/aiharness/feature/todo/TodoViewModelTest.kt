package dev.aiharness.feature.todo

import androidx.lifecycle.viewModelScope
import dev.aiharness.core.data.todo.Todo
import dev.aiharness.core.data.todo.TodoAction
import dev.aiharness.core.data.todo.TodoChange
import dev.aiharness.core.data.todo.TodoDetails
import dev.aiharness.core.data.todo.TodoMutation
import dev.aiharness.core.data.todo.TodoMutation.Rejected
import dev.aiharness.core.data.todo.TodoPriority
import dev.aiharness.core.data.todo.TodoRecurrenceAnchor
import dev.aiharness.core.data.todo.TodoRepository
import dev.aiharness.core.data.todo.TodoSource
import dev.aiharness.core.data.todo.TodoSubtask
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TodoViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val repo = TestRepository()
    private lateinit var vm: TodoViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        vm = TodoViewModel(repo)
    }

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun `edit saves with displayed version and preserves fields outside the slice`() = runTest(dispatcher) {
        val base = task()
        vm.openEditor(base)
        vm.editDetails { it.copy(title = "  Edited ", note = "Notes", dueAt = null, priority = TodoPriority.HIGH) }
        val expected = base.details.copy(title = "Edited", note = "Notes", dueAt = null, priority = TodoPriority.HIGH)
        repo.updateResult = applied(base.copy(version = 8, details = expected), TodoAction.UPDATE)

        vm.save()
        runCurrent()

        assertEquals(listOf(Triple(base.id, 7L, expected)), repo.updates)
        assertNull(vm.state.value.editor)
        assertEquals(TodoAction.UPDATE, vm.state.value.undo?.action)
    }

    @Test
    fun `conflict keeps the dirty draft and needs explicit reload before a new save`() = runTest(dispatcher) {
        val base = task()
        val latest = base.copy(version = 8, details = base.details.copy(title = "From another writer"))
        repo.rows.value = listOf(base)
        runCurrent()
        vm.openEditor(base)
        vm.editDetails { it.copy(title = "Local draft") }
        repo.rows.value = listOf(latest)
        repo.current = latest
        repo.updateResult = Rejected.CONFLICT
        runCurrent()

        vm.save()
        runCurrent()
        val conflicted = assertNotNull(vm.state.value.editor)
        assertTrue(conflicted.stale)
        assertEquals("Local draft", conflicted.details.title)
        assertEquals(TodoFeedback.EDIT_STALE, conflicted.feedback)
        assertEquals(base.version, repo.updates.single().second)
        assertNull(vm.state.value.undo)
        vm.save()
        runCurrent()
        assertEquals(1, repo.updates.size)

        vm.reloadEditor()
        runCurrent()
        val reloaded = assertNotNull(vm.state.value.editor)
        assertFalse(reloaded.stale)
        assertEquals(latest, reloaded.base)
        assertEquals(latest.details, reloaded.details)
    }

    @Test
    fun `create requires a title and transient failure leaves draft available to retry`() = runTest(dispatcher) {
        vm.openEditor()
        vm.save()
        runCurrent()
        assertTrue(repo.creates.isEmpty())
        vm.editDetails { it.copy(title = "  Draft  ") }
        repo.failCreate = true
        vm.save()
        runCurrent()
        assertEquals("  Draft  ", vm.state.value.editor?.details?.title)
        assertEquals(TodoFeedback.WRITE_FAILED, vm.state.value.editor?.feedback)
        assertNull(vm.state.value.undo)

        repo.failCreate = false
        vm.save()
        runCurrent()
        assertEquals(TodoDetails(title = "Draft"), repo.creates.single())
        assertNull(vm.state.value.editor)
        assertEquals(TodoAction.CREATE, vm.state.value.undo?.action)
    }

    @Test
    fun `delete waits for confirmation and uses the originally shown version`() = runTest(dispatcher) {
        val base = task()
        vm.requestDelete(base)
        runCurrent()
        assertTrue(repo.deletes.isEmpty())
        vm.cancelDelete()
        vm.confirmDelete()
        runCurrent()
        assertTrue(repo.deletes.isEmpty())

        vm.requestDelete(base)
        repo.rows.value = listOf(base.copy(version = 8))
        repo.deleteResult = Rejected.CONFLICT
        runCurrent()
        vm.confirmDelete()
        runCurrent()
        assertEquals(listOf(base.id to 7L), repo.deletes)
        assertNull(vm.state.value.pendingDelete)
        assertEquals(TodoFeedback.ROW_STALE, vm.state.value.feedback)
    }

    @Test
    fun `a transient undo failure keeps the repository token and success consumes the offer`() = runTest(dispatcher) {
        val base = task()
        repo.completeResult = applied(base.copy(completedAt = 2, version = 8), TodoAction.COMPLETE)
        vm.complete(base)
        runCurrent()
        val offer = vm.state.value.undo
        assertNotNull(offer)

        repo.failUndo = true
        vm.undo()
        runCurrent()
        assertEquals(TodoFeedback.UNDO_FAILED, vm.state.value.feedback)
        assertEquals(offer, vm.state.value.undo)

        repo.failUndo = false
        repo.undoResult = applied(base.copy(version = 9), TodoAction.UNDO)
        vm.undo()
        runCurrent()
        assertEquals(listOf(base.id to "token", base.id to "token"), repo.undos)
        assertEquals(TodoFeedback.UNDONE, vm.state.value.feedback)
        assertNull(vm.state.value.undo)
    }

    @Test
    fun `a rejected write does not replace an undo offer and stale undo is not retried`() = runTest(dispatcher) {
        val base = task()
        repo.restoreResult = applied(base.copy(version = 8), TodoAction.RESTORE)
        vm.restore(base.copy(deletedAt = 4))
        runCurrent()
        assertEquals(listOf(base.id to 7L), repo.restores)
        assertEquals(TodoAction.RESTORE, vm.state.value.undo?.action)

        repo.completeResult = Rejected.NO_CHANGE
        vm.complete(base)
        runCurrent()
        assertEquals(TodoFeedback.NO_CHANGE, vm.state.value.feedback)
        assertEquals(TodoAction.RESTORE, vm.state.value.undo?.action)

        repo.undoResult = Rejected.CONFLICT
        vm.undo()
        runCurrent()
        assertEquals(TodoFeedback.UNDO_STALE, vm.state.value.feedback)
        assertNull(vm.state.value.undo)
        vm.undo()
        runCurrent()
        assertEquals(listOf(base.id to "token"), repo.undos)
    }

    @Test
    fun `retry recovers active feed without losing the independent trash feed`() = runTest(dispatcher) {
        val trashed = task().copy(deletedAt = 4)
        repo.trash.value = listOf(trashed)
        repo.failObserve = true
        vm.retryFeed(inTrash = false)
        runCurrent()
        assertEquals(TodoFeed.Failed, vm.state.value.tasks)
        assertEquals(TodoFeed.Loaded(listOf(trashed)), vm.state.value.trash)

        repo.failObserve = false
        vm.retryFeed(inTrash = false)
        runCurrent()
        assertEquals(TodoFeed.Loaded(emptyList()), vm.state.value.tasks)
        assertEquals(TodoFeed.Loaded(listOf(trashed)), vm.state.value.trash)
    }

    @Test
    fun `repeat draft needs a deadline and only saves a valid bounded interval`() = runTest(dispatcher) {
        val zone = ZoneId.of("America/New_York")
        vm.openEditor()
        vm.editDetails { it.copy(title = "Recurring fixture") }
        vm.selectRepeat(TodoRepeatMode.WEEKLY, zone)
        assertEquals(TodoRepeatMode.NONE, vm.state.value.editor?.repeat?.mode)
        vm.editDetails { it.copy(dueAt = 123L) }
        vm.selectRepeat(TodoRepeatMode.WEEKLY, zone)
        assertEquals(zone, vm.state.value.editor?.repeatZone)
        for (invalid in listOf("", "0", "367", "1.5", "1e2", "-1", "9999999999999")) {
            vm.editRepeatInterval(invalid)
            assertEquals(invalid, vm.state.value.editor?.repeat?.interval)
            assertFalse(assertNotNull(vm.state.value.editor).canSave)
            vm.save()
            runCurrent()
            assertTrue(repo.creates.isEmpty())
        }
        vm.editRepeatInterval("366")
        assertTrue(assertNotNull(vm.state.value.editor).canSave)
        vm.save()
        runCurrent()
        assertEquals(TodoDetails("Recurring fixture", dueAt = 123L, recurrenceRule = "FREQ=WEEKLY;INTERVAL=366",
            recurrenceAnchor = TodoRecurrenceAnchor(123L, zone.id)), repo.creates.single())
    }

    @Test
    fun `weekly rule stays untouched until explicitly replaced and keeps its fixed zone on conflict`() = runTest(dispatcher) {
        val zone = ZoneId.of("America/New_York")
        val base = task().let { it.copy(details = it.details.copy(recurrenceRule = "RRULE:BYDAY=WE,MO;FREQ=WEEKLY",
            recurrenceAnchor = TodoRecurrenceAnchor(123L, zone.id))) }
        vm.openEditor(base)
        val repeat = assertNotNull(vm.state.value.editor).repeat
        assertEquals(TodoRepeatMode.WEEKLY, repeat.mode)
        assertEquals(setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY), repeat.byDay)
        vm.editRepeatInterval("01") // An equivalent interval must not rewrite the saved rule.
        vm.editDetails { it.copy(note = "Ordinary edit") }
        vm.save()
        runCurrent()
        assertEquals(base.details.copy(note = "Ordinary edit"), repo.updates.single().third)

        vm.openEditor(base)
        vm.editDetails { it.copy(dueAt = 321L) }
        vm.selectRepeat(TodoRepeatMode.MONTHLY, ZoneId.of("Asia/Shanghai"))
        vm.editRepeatInterval("2")
        repo.updateResult = Rejected.CONFLICT
        vm.save()
        runCurrent()
        val editor = assertNotNull(vm.state.value.editor)
        assertTrue(editor.stale)
        assertEquals("2", editor.repeat.interval)
        assertEquals(zone, editor.repeatZone)
        assertEquals(base.version, repo.updates.last().second)
        assertEquals(base.details.copy(dueAt = 321L, recurrenceRule = "FREQ=MONTHLY;INTERVAL=2",
            recurrenceAnchor = TodoRecurrenceAnchor(321L, zone.id)), repo.updates.last().third)
    }

    @Test
    fun `picking and reverting simple repeat options does not rewrite the saved rule`() = runTest(dispatcher) {
        val base = task().let { it.copy(details = it.details.copy(recurrenceRule = "RRULE:FREQ=MONTHLY",
            recurrenceAnchor = TodoRecurrenceAnchor(10L, "UTC"))) }
        vm.openEditor(base)
        vm.selectRepeat(TodoRepeatMode.DAILY, ZoneId.of("Asia/Shanghai"))
        vm.selectRepeat(TodoRepeatMode.MONTHLY, ZoneId.of("Asia/Shanghai"))
        vm.save()
        runCurrent()
        assertEquals(base.details, repo.updates.single().third)
    }

    @Test
    fun `turning repeat off clears the rule without clearing the deadline`() = runTest(dispatcher) {
        val base = task().let { it.copy(details = it.details.copy(recurrenceAnchor = TodoRecurrenceAnchor(123L, "UTC"))) }
        vm.openEditor(base)
        vm.selectRepeat(TodoRepeatMode.NONE, ZoneId.of("Asia/Shanghai"))
        vm.save()
        runCurrent()
        assertEquals(base.details.copy(recurrenceRule = null, recurrenceAnchor = null), repo.updates.single().third)
    }

    @Test
    fun `turning repeat off still labels and edits a New York deadline on a Los Angeles device`() = runTest(dispatcher) {
        val newYork = ZoneId.of("America/New_York")
        val deviceZone = ZoneId.of("America/Los_Angeles")
        // The second 01:30 in New York's fall overlap, including hidden seconds and milliseconds.
        val due = Instant.parse("2026-11-01T06:30:19.112Z").toEpochMilli()
        val base = task().let { it.copy(details = it.details.copy(dueAt = due,
            recurrenceAnchor = TodoRecurrenceAnchor(due, newYork.id))) }
        vm.openEditor(base)
        assertEquals(TodoDeadlineZone(newYork, inlineZoneId = null, pickerZoneId = newYork.id),
            assertNotNull(vm.state.value.editor).deadlineZone(deviceZone))

        vm.selectRepeat(TodoRepeatMode.NONE, deviceZone)
        val editor = assertNotNull(vm.state.value.editor)
        assertEquals(TodoRepeatMode.NONE, editor.repeat.mode)
        val policy = editor.deadlineZone(deviceZone)
        assertEquals(TodoDeadlineZone(newYork, inlineZoneId = newYork.id, pickerZoneId = newYork.id), policy)
        val displayed = Instant.ofEpochMilli(due).atZone(policy.zone)
        assertEquals(LocalTime.of(1, 30, 19, 112_000_000), displayed.toLocalTime())
        assertEquals(due, resolveDeadline(displayed.toLocalDate(), LocalTime.of(1, 30), policy.zone, due))
        assertEquals(Instant.parse("2026-11-01T07:30:00Z").toEpochMilli(),
            resolveDeadline(displayed.toLocalDate(), LocalTime.of(2, 30), policy.zone, due))

        vm.save()
        runCurrent()
        val saved = repo.updates.single().third
        assertEquals(due, saved.dueAt)
        assertNull(saved.recurrenceRule)
        assertNull(saved.recurrenceAnchor)
        vm.openEditor(base.copy(details = saved))
        assertEquals(TodoDeadlineZone(deviceZone, inlineZoneId = null, pickerZoneId = null),
            assertNotNull(vm.state.value.editor).deadlineZone(deviceZone))
    }

    @Test
    fun `device zone needs no extra deadline or time dialog label`() {
        val deviceZone = ZoneId.of("America/Los_Angeles")
        val expected = TodoDeadlineZone(deviceZone, inlineZoneId = null, pickerZoneId = null)
        assertEquals(expected, TodoEditor().deadlineZone(deviceZone))
        val base = task()
        assertEquals(expected, TodoEditor(base).deadlineZone(deviceZone))
        val localSeries = base.copy(details = base.details.copy(recurrenceAnchor = TodoRecurrenceAnchor(123L, deviceZone.id)))
        assertEquals(expected, TodoEditor(localSeries).deadlineZone(deviceZone))
    }

    @Test
    fun `advanced occurrence has distinct completion feedback with the existing undo token`() = runTest(dispatcher) {
        val base = task()
        val advanced = applied(base.copy(version = base.version + 1, details = base.details.copy(dueAt = 999L)), TodoAction.COMPLETE)
        repo.completeResult = advanced.copy(change = advanced.change.copy(recurrenceAdvanced = true))
        vm.complete(base)
        runCurrent()
        assertEquals(advanced.change.undoToken, vm.state.value.undo?.undoToken)
        assertTrue(assertNotNull(vm.state.value.undo).recurrenceAdvanced)
    }

    @Test
    fun `closing an untouched editor needs no confirmation`() = runTest(dispatcher) {
        vm.openEditor()
        assertTrue(vm.confirmCloseEditor())
        vm.openEditor()
        vm.editDetails { it.copy(title = "x") }
        vm.editDetails { it.copy(title = "") }
        assertTrue(vm.confirmCloseEditor(), "reverting to the original is not a change")
        vm.closeEditor()
        vm.openEditor(task())
        assertTrue(vm.confirmCloseEditor())
        assertFalse(assertNotNull(vm.state.value.editor).discardPending)
    }

    @Test
    fun `dirty draft survives a close request until discard is confirmed`() = runTest(dispatcher) {
        vm.openEditor()
        vm.editDetails { it.copy(title = "TestTodoA", note = "note") }

        assertFalse(vm.confirmCloseEditor())
        val pending = assertNotNull(vm.state.value.editor)
        assertTrue(pending.discardPending)
        assertEquals("TestTodoA", pending.details.title)

        vm.keepEditing()
        assertFalse(assertNotNull(vm.state.value.editor).discardPending)
        vm.discardEditor()
        assertNotNull(vm.state.value.editor, "discard without a pending confirmation is ignored")

        assertFalse(vm.confirmCloseEditor())
        vm.discardEditor()
        assertNull(vm.state.value.editor)
        assertTrue(repo.updates.isEmpty())
    }

    @Test
    fun `a repeat-only change also counts as unsaved`() = runTest(dispatcher) {
        val base = task().let { it.copy(details = it.details.copy(recurrenceRule = null)) }
        vm.openEditor(base)
        vm.selectRepeat(TodoRepeatMode.DAILY, ZoneId.of("Asia/Shanghai"))
        assertEquals(TodoRepeatMode.DAILY, assertNotNull(vm.state.value.editor).repeat.mode)
        assertEquals(base.details, assertNotNull(vm.state.value.editor).details)
        assertFalse(vm.confirmCloseEditor())
    }

    private class TestRepository : TodoRepository {
        val rows = MutableStateFlow<List<Todo>>(emptyList())
        val trash = MutableStateFlow<List<Todo>>(emptyList())
        val creates = mutableListOf<TodoDetails>()
        val updates = mutableListOf<Triple<String, Long, TodoDetails>>()
        val deletes = mutableListOf<Pair<String, Long>>()
        val restores = mutableListOf<Pair<String, Long>>()
        val undos = mutableListOf<Pair<String, String>>()
        var failObserve = false
        var failCreate = false
        var failUndo = false
        var current: Todo? = null
        var updateResult: TodoMutation = Rejected.NO_CHANGE
        var completeResult: TodoMutation = Rejected.NO_CHANGE
        var deleteResult: TodoMutation = Rejected.NO_CHANGE
        var restoreResult: TodoMutation = Rejected.NO_CHANGE
        var undoResult: TodoMutation = Rejected.ALREADY_UNDONE

        override fun observeTodos() = flow {
            check(!failObserve)
            rows.collect { emit(it) }
        }
        override fun observeTrash() = trash
        override suspend fun get(id: String, includeDeleted: Boolean) = current

        override suspend fun create(details: TodoDetails): TodoMutation.Applied {
            check(!failCreate)
            creates += details
            return applied(task().copy(details = details), TodoAction.CREATE)
        }

        override suspend fun update(id: String, expectedVersion: Long, details: TodoDetails): TodoMutation {
            updates += Triple(id, expectedVersion, details)
            return updateResult
        }

        override suspend fun complete(id: String, expectedVersion: Long) = completeResult

        override suspend fun softDelete(id: String, expectedVersion: Long): TodoMutation {
            deletes += id to expectedVersion
            return deleteResult
        }

        override suspend fun restore(id: String, expectedVersion: Long): TodoMutation {
            restores += id to expectedVersion
            return restoreResult
        }

        override suspend fun queryPage(scope: dev.aiharness.core.data.todo.TodoQueryScope, offset: Int, limit: Int): dev.aiharness.core.data.todo.TodoQueryPage = error("Unused in UI tests")

        override suspend fun undo(id: String, token: String, expectedVersion: Long?): TodoMutation {
            undos += id to token
            check(!failUndo)
            return undoResult
        }
    }

    @Test
    fun `postpone adds 24 hours to an existing deadline`() = runTest(dispatcher) {
        val due = Instant.parse("2026-11-25T09:00:00Z").toEpochMilli()
        val base = task().let { it.copy(details = it.details.copy(dueAt = due)) }
        val expected = base.details.copy(dueAt = due + 86_400_000L)
        repo.updateResult = applied(base.copy(details = expected), TodoAction.UPDATE)

        vm.postpone(base)
        runCurrent()

        assertEquals(Triple(base.id, base.version, expected), repo.updates.single())
    }

    @Test
    fun `postpone without a deadline sets tomorrow 09h00`() = runTest(dispatcher) {
        val base = task().let { it.copy(details = it.details.copy(dueAt = null)) }
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        repo.updateResult = applied(base, TodoAction.UPDATE)

        vm.postpone(base)
        runCurrent()

        val due = Instant.ofEpochMilli(assertNotNull(repo.updates.single().third.dueAt)).atZone(zone)
        // Allow for the call crossing midnight between the two clock reads.
        assertTrue(due.toLocalDate() in today.plusDays(1)..LocalDate.now(zone).plusDays(1))
        assertEquals(LocalTime.of(9, 0), due.toLocalTime())
    }

    @Test
    fun `addTag trims and deduplicates`() = runTest(dispatcher) {
        vm.openEditor()
        vm.addTag("work")
        vm.addTag("  work  ")
        vm.addTag("")
        assertEquals(listOf("work"), vm.state.value.editor?.details?.tags)

        val maxLengthTag = "x".repeat(50)
        vm.addTag("  ${maxLengthTag}suffix  ")
        vm.addTag(maxLengthTag)
        assertEquals(listOf("work", maxLengthTag), vm.state.value.editor?.details?.tags)
    }

    @Test
    fun `addTag enforces 20 tag limit`() = runTest(dispatcher) {
        vm.openEditor()
        repeat(22) { vm.addTag("tag$it") }
        assertEquals(20, vm.state.value.editor?.details?.tags?.size)
    }

    @Test
    fun `removeTag removes the named tag`() = runTest(dispatcher) {
        vm.openEditor()
        vm.addTag("a")
        vm.addTag("b")
        vm.addTag("c")
        vm.removeTag("b")
        assertEquals(listOf("a", "c"), vm.state.value.editor?.details?.tags)
    }

    @Test
    fun `addSubtask and toggleSubtask work correctly`() = runTest(dispatcher) {
        vm.openEditor()
        vm.addSubtask("  step 1  ")
        vm.addSubtask("  ")
        assertEquals(listOf(TodoSubtask("step 1")), vm.state.value.editor?.details?.subtasks)
        vm.toggleSubtask(0)
        assertTrue(vm.state.value.editor?.details?.subtasks?.get(0)?.completed == true)
        vm.toggleSubtask(0)
        assertEquals(listOf(TodoSubtask("step 1")), vm.state.value.editor?.details?.subtasks)
        vm.removeSubtask(0)
        assertTrue(vm.state.value.editor?.details?.subtasks?.isEmpty() == true)

        val maxLengthTitle = "x".repeat(200)
        vm.addSubtask("  ${maxLengthTitle}suffix  ")
        repeat(31) { vm.addSubtask("step $it") }
        vm.toggleSubtask(-1)
        vm.removeSubtask(30)
        val subtasks = assertNotNull(vm.state.value.editor).details.subtasks
        assertEquals(30, subtasks.size)
        assertEquals(TodoSubtask(maxLengthTitle), subtasks.first())
        assertEquals(TodoSubtask("step 28"), subtasks.last())
    }

    @Test
    fun `toggleByDay adds and removes weekdays from weekly repeat`() = runTest(dispatcher) {
        val due = Instant.parse("2026-11-25T09:00:00Z").toEpochMilli() // Wednesday
        val base = task().let { it.copy(details = it.details.copy(dueAt = due)) }
        vm.openEditor(base)
        vm.selectRepeat(TodoRepeatMode.WEEKLY, ZoneId.of("UTC"))
        vm.toggleByDay(DayOfWeek.WEDNESDAY)
        assertEquals(setOf(DayOfWeek.WEDNESDAY), vm.state.value.editor?.repeat?.byDay)
        vm.toggleByDay(DayOfWeek.FRIDAY)
        assertEquals(setOf(DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY), vm.state.value.editor?.repeat?.byDay)
        vm.toggleByDay(DayOfWeek.WEDNESDAY)
        assertEquals(setOf(DayOfWeek.FRIDAY), vm.state.value.editor?.repeat?.byDay)
        vm.toggleByDay(DayOfWeek.FRIDAY)
        assertTrue(assertNotNull(vm.state.value.editor).repeat.byDay.isEmpty())
        assertTrue(assertNotNull(vm.state.value.editor).canSave)
    }

    @Test
    fun `canSave is false when due weekday not in byDay`() = runTest(dispatcher) {
        // Wednesday in UTC, but still Tuesday in the series' fixed time zone.
        val due = Instant.parse("2026-11-25T01:00:00Z").toEpochMilli()
        val base = task().let { it.copy(details = it.details.copy(dueAt = due, recurrenceRule = null)) }
        vm.openEditor(base)
        vm.selectRepeat(TodoRepeatMode.WEEKLY, ZoneId.of("America/New_York"))
        vm.toggleByDay(DayOfWeek.WEDNESDAY)
        assertFalse(assertNotNull(vm.state.value.editor).canSave)
        vm.save()
        runCurrent()
        assertTrue(repo.updates.isEmpty())
        vm.toggleByDay(DayOfWeek.TUESDAY)
        assertTrue(assertNotNull(vm.state.value.editor).canSave)
        vm.editDetails { it.copy(dueAt = null) }
        assertTrue(assertNotNull(vm.state.value.editor).canSave)
    }

    @Test
    fun `BYDAY is included in saved recurrence rule`() = runTest(dispatcher) {
        val due = Instant.parse("2026-11-25T09:00:00Z").toEpochMilli() // Wednesday
        val base = task().let { it.copy(details = it.details.copy(dueAt = due, recurrenceRule = null)) }
        vm.openEditor(base)
        vm.selectRepeat(TodoRepeatMode.WEEKLY, ZoneId.of("UTC"))
        vm.editRepeatInterval("1")
        vm.toggleByDay(DayOfWeek.FRIDAY)
        vm.toggleByDay(DayOfWeek.WEDNESDAY)
        repo.updateResult = applied(base.copy(version = 8), TodoAction.UPDATE)
        vm.save()
        runCurrent()
        val saved = repo.updates.single().third
        assertEquals("FREQ=WEEKLY;INTERVAL=1;BYDAY=WE,FR", saved.recurrenceRule)
        assertEquals(TodoRecurrenceAnchor(due, "UTC"), saved.recurrenceAnchor)

        vm.openEditor(base.copy(details = saved))
        vm.toggleByDay(DayOfWeek.FRIDAY)
        vm.save()
        runCurrent()
        assertEquals("FREQ=WEEKLY;INTERVAL=1;BYDAY=WE", repo.updates.last().third.recurrenceRule)
    }

    private companion object {
        fun task() = Todo("task", TodoDetails(
            title = "Task", dueAt = 123L, tags = listOf("work"), source = TodoSource.MEETING,
            sourceRef = "local-ref", subtasks = listOf(TodoSubtask("step")), recurrenceRule = "FREQ=DAILY",
        ), 1L, 1L, null, null, 7L)

        fun applied(todo: Todo, action: TodoAction) = TodoMutation.Applied(
            todo, TodoChange(action, todo.id, 2L, "token".takeUnless { action == TodoAction.UNDO }),
        )
    }
}
