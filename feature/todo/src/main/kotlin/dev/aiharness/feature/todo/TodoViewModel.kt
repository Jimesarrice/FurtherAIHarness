package dev.aiharness.feature.todo

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.data.todo.Todo
import dev.aiharness.core.data.todo.TodoChange
import dev.aiharness.core.data.todo.TodoDetails
import dev.aiharness.core.data.todo.TodoMutation
import dev.aiharness.core.data.todo.TodoMutation.Rejected
import dev.aiharness.core.data.todo.TodoRecurrence
import dev.aiharness.core.data.todo.TodoRecurrenceAnchor
import dev.aiharness.core.data.todo.TodoRecurrenceValidationException
import dev.aiharness.core.data.todo.TodoRepository
import dev.aiharness.core.data.todo.TodoSubtask
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal const val TODO_TAG_LIMIT = 20
internal const val TODO_SUBTASK_LIMIT = 30

internal sealed interface TodoFeed {
    data object Loading : TodoFeed
    data object Failed : TodoFeed
    data class Loaded(val rows: List<Todo>) : TodoFeed
}

internal enum class TodoFeedback {
    WRITE_FAILED, EDIT_STALE, ROW_STALE, ROW_MISSING, NO_CHANGE, RELOAD_FAILED,
    UNDO_FAILED, UNDO_STALE, UNDONE, INVALID_RECURRENCE,
}

internal enum class TodoRepeatMode { NONE, DAILY, WEEKLY, MONTHLY, CUSTOM }

internal data class TodoRepeatDraft(
    val mode: TodoRepeatMode,
    val interval: String = "1",
    val zone: ZoneId? = null,
    val byDay: Set<DayOfWeek> = emptySet(),
) {
    val intervalValue: Int?
        get() = interval.takeIf { value -> value.all { it in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 1..366 }

    fun toRule(): String = buildString {
        append("FREQ=${mode.name};INTERVAL=${checkNotNull(intervalValue)}")
        if (mode == TodoRepeatMode.WEEKLY && byDay.isNotEmpty()) {
            append(";BYDAY=")
            append(byDay.sorted().joinToString(",") { dayCode.getValue(it) })
        }
    }

    companion object {
        private val dayMap = mapOf(
            "MO" to DayOfWeek.MONDAY, "TU" to DayOfWeek.TUESDAY, "WE" to DayOfWeek.WEDNESDAY,
            "TH" to DayOfWeek.THURSDAY, "FR" to DayOfWeek.FRIDAY, "SA" to DayOfWeek.SATURDAY, "SU" to DayOfWeek.SUNDAY,
        )
        private val dayCode = dayMap.entries.associate { (code, day) -> day to code }

        fun from(details: TodoDetails): TodoRepeatDraft {
            val anchor = details.recurrenceAnchor ?: return TodoRepeatDraft(TodoRepeatMode.NONE)
            val zone = ZoneId.of(anchor.zoneId)
            val ruleText = details.recurrenceRule.orEmpty()
            val rule = TodoRecurrence.parse(ruleText)
            val mode = when (rule?.frequency) {
                TodoRecurrence.Frequency.DAILY -> TodoRepeatMode.DAILY
                TodoRecurrence.Frequency.WEEKLY -> TodoRepeatMode.WEEKLY
                TodoRecurrence.Frequency.MONTHLY -> TodoRepeatMode.MONTHLY
                null -> TodoRepeatMode.CUSTOM
            }
            // The parser has already validated the weekday tokens and the frequency.
            val byDay = if (rule?.hasExplicitWeekdays == true) {
                ruleText.removePrefix("RRULE:").split(';').first { it.startsWith("BYDAY=") }
                    .substringAfter('=').split(',').map { dayMap.getValue(it) }.toSet()
            } else emptySet()
            return TodoRepeatDraft(mode, rule?.interval?.toString() ?: "1", zone, byDay)
        }
    }
}

internal data class TodoEditor(
    // Hold the version that the user actually opened; a newer Flow emission must not silently rebase a draft.
    val base: Todo? = null,
    val details: TodoDetails = base?.details ?: TodoDetails(title = ""),
    val stale: Boolean = false,
    val feedback: TodoFeedback? = null,
    val repeatEdit: TodoRepeatDraft? = null,
    val discardPending: Boolean = false,
) {
    val repeat: TodoRepeatDraft get() = repeatEdit ?: TodoRepeatDraft.from(details)
    val dirty: Boolean
        get() = details != (base?.details ?: TodoDetails(title = "")) ||
            (repeatEdit != null && repeatEdit != TodoRepeatDraft.from(details))
    val repeatZone: ZoneId? get() = repeat.zone
    val repeatWeekdayMismatch: Boolean
        get() {
            val dueAt = details.dueAt ?: return false // Clearing the deadline also clears the series.
            val draft = repeat
            return draft.mode == TodoRepeatMode.WEEKLY && draft.byDay.isNotEmpty() &&
                Instant.ofEpochMilli(dueAt).atZone(draft.zone ?: ZoneId.systemDefault()).dayOfWeek !in draft.byDay
        }
    val canSave: Boolean
        get() = !stale && details.title.isNotBlank() &&
            (details.dueAt == null || repeatEdit == null || repeatEdit.mode == TodoRepeatMode.NONE || repeatEdit.intervalValue != null) &&
            !repeatWeekdayMismatch

    fun detailsForSave(): TodoDetails {
        val edited = details.copy(title = details.title.trim())
        val draft = repeatEdit ?: return edited
        val original = TodoRepeatDraft.from(details)
        if (draft.mode == TodoRepeatMode.NONE) {
            return if (original.mode == TodoRepeatMode.NONE) edited else edited.copy(recurrenceRule = null, recurrenceAnchor = null)
        }
        val due = details.dueAt ?: return edited // The repository clears an enabled series with its deadline.
        if (draft.mode == original.mode && draft.intervalValue == original.intervalValue && draft.byDay == original.byDay) {
            return edited
        }
        return edited.copy(
            recurrenceRule = draft.toRule(),
            recurrenceAnchor = TodoRecurrenceAnchor(due, checkNotNull(draft.zone).id),
        )
    }
}

internal data class TodoUiState(
    val tasks: TodoFeed = TodoFeed.Loading,
    val trash: TodoFeed = TodoFeed.Loading,
    val editor: TodoEditor? = null,
    val pendingDelete: Todo? = null,
    val busy: Boolean = false,
    val undo: TodoChange? = null,
    val feedback: TodoFeedback? = null,
)

@HiltViewModel
internal class TodoViewModel @Inject constructor(private val repository: TodoRepository) : ViewModel() {
    private val mutableState = MutableStateFlow(TodoUiState())
    val state = mutableState.asStateFlow()
    private var tasksJob: Job? = null
    private var trashJob: Job? = null

    init {
        retryFeed(inTrash = false)
        retryFeed(inTrash = true)
    }

    fun retryFeed(inTrash: Boolean) {
        fun publish(feed: TodoFeed) {
            mutableState.update { if (inTrash) it.copy(trash = feed) else it.copy(tasks = feed) }
        }
        (if (inTrash) trashJob else tasksJob)?.cancel()
        publish(TodoFeed.Loading)
        val job = viewModelScope.launch {
            try {
                val rows = if (inTrash) repository.observeTrash() else repository.observeTodos()
                rows.collect { publish(TodoFeed.Loaded(it)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                publish(TodoFeed.Failed)
            }
        }
        if (inTrash) trashJob = job else tasksJob = job
    }

    fun openEditor(todo: Todo? = null) {
        if (!idleOnList()) return
        mutableState.update { it.copy(editor = TodoEditor(todo), feedback = null) }
    }

    fun closeEditor() {
        if (!state.value.busy) mutableState.update { it.copy(editor = null) }
    }

    /**
     * Back, scrim, swipe and Cancel ask first. Returns true when nothing would be lost and the
     * caller may close; otherwise asks the user to confirm discarding the draft.
     */
    fun confirmCloseEditor(): Boolean {
        val current = state.value
        val editor = current.editor ?: return true
        if (current.busy) return false
        if (!editor.dirty) return true
        mutableState.update { it.copy(editor = it.editor?.copy(discardPending = true)) }
        return false
    }

    fun keepEditing() {
        mutableState.update { it.copy(editor = it.editor?.copy(discardPending = false)) }
    }

    fun discardEditor() {
        if (state.value.editor?.discardPending == true) closeEditor()
    }

    fun editDetails(transform: (TodoDetails) -> TodoDetails) {
        mutableState.update { state ->
            val editor = state.editor
            if (state.busy || editor == null) state else state.copy(editor = editor.copy(
                details = transform(editor.details),
                feedback = editor.feedback.takeIf { editor.stale },
            ))
        }
    }

    fun addTag(tag: String) {
        val trimmed = tag.trim().take(50)
        if (trimmed.isEmpty()) return
        editDetails { details ->
            if (trimmed in details.tags || details.tags.size >= TODO_TAG_LIMIT) details
            else details.copy(tags = details.tags + trimmed)
        }
    }

    fun removeTag(tag: String) = editDetails { it.copy(tags = it.tags - tag) }

    fun addSubtask(title: String) {
        val trimmed = title.trim().take(200)
        if (trimmed.isEmpty()) return
        editDetails { details ->
            if (details.subtasks.size >= TODO_SUBTASK_LIMIT) details
            else details.copy(subtasks = details.subtasks + TodoSubtask(trimmed))
        }
    }

    fun removeSubtask(index: Int) = editDetails { details ->
        if (index !in details.subtasks.indices) details
        else details.copy(subtasks = details.subtasks.toMutableList().apply { removeAt(index) })
    }

    fun toggleSubtask(index: Int) = editDetails { details ->
        if (index !in details.subtasks.indices) details
        else details.copy(subtasks = details.subtasks.mapIndexed { i, subtask ->
            if (i == index) subtask.copy(completed = !subtask.completed) else subtask
        })
    }

    fun selectRepeat(mode: TodoRepeatMode, defaultZone: ZoneId) = editRepeat { editor ->
        val current = editor.repeat
        if (editor.details.dueAt == null || mode == current.mode || mode == TodoRepeatMode.CUSTOM) current
        else TodoRepeatDraft(mode, current.interval, current.zone ?: defaultZone)
    }

    fun editRepeatInterval(value: String) = editRepeat { editor ->
        val current = editor.repeat
        if (editor.details.dueAt == null || current.mode == TodoRepeatMode.NONE || current.mode == TodoRepeatMode.CUSTOM) current
        else current.copy(interval = value)
    }

    fun toggleByDay(day: DayOfWeek) = editRepeat { editor ->
        val current = editor.repeat
        if (editor.details.dueAt == null || current.mode != TodoRepeatMode.WEEKLY) current
        else current.copy(byDay = if (day in current.byDay) current.byDay - day else current.byDay + day)
    }

    private fun editRepeat(transform: (TodoEditor) -> TodoRepeatDraft) {
        mutableState.update { state ->
            val editor = state.editor ?: return@update state
            if (state.busy) return@update state
            val repeat = transform(editor)
            if (repeat == editor.repeat) state else state.copy(editor = editor.copy(
                repeatEdit = repeat,
                feedback = editor.feedback.takeIf { editor.stale },
            ))
        }
    }

    fun save() {
        val editor = state.value.editor ?: return
        if (!editor.canSave) return
        val details = editor.detailsForSave()
        runWrite(onFailure = { editorFeedback(TodoFeedback.WRITE_FAILED) }) {
            val base = editor.base
            val result = try {
                if (base == null) repository.create(details) else repository.update(base.id, base.version, details)
            } catch (_: TodoRecurrenceValidationException) {
                editorFeedback(TodoFeedback.INVALID_RECURRENCE)
                return@runWrite
            }
            when (result) {
                is TodoMutation.Applied -> mutableState.update {
                    it.copy(editor = null, undo = result.change.takeIf { change -> change.undoToken != null }, feedback = null)
                }
                Rejected.NO_CHANGE -> mutableState.update { it.copy(editor = null) }
                Rejected.CONFLICT, Rejected.NOT_FOUND -> editorFeedback(TodoFeedback.EDIT_STALE, stale = true)
                Rejected.ALREADY_UNDONE -> editorFeedback(TodoFeedback.WRITE_FAILED)
            }
        }
    }

    fun reloadEditor() {
        val editor = state.value.editor?.takeIf { it.stale } ?: return
        val base = editor.base ?: return
        runWrite(onFailure = { editorFeedback(TodoFeedback.RELOAD_FAILED, stale = true) }) {
            val latest = repository.get(base.id)
            mutableState.update {
                if (latest == null) it.copy(editor = null, feedback = TodoFeedback.ROW_MISSING)
                else it.copy(editor = TodoEditor(latest))
            }
        }
    }

    fun requestDelete(todo: Todo) {
        if (idleOnList()) mutableState.update { it.copy(pendingDelete = todo) }
    }

    fun cancelDelete() {
        if (!state.value.busy) mutableState.update { it.copy(pendingDelete = null) }
    }

    fun confirmDelete() {
        if (state.value.busy) return
        val todo = state.value.pendingDelete ?: return
        mutableState.update { it.copy(pendingDelete = null) }
        mutateRow { repository.softDelete(todo.id, todo.version) }
    }

    fun complete(todo: Todo) = mutateRow { repository.complete(todo.id, todo.version) }
    fun restore(todo: Todo) = mutateRow { repository.restore(todo.id, todo.version) }

    /** Push the deadline back by 24 hours, or set it to 09:00 tomorrow in the device time zone. */
    fun postpone(todo: Todo) {
        mutateRow {
            val oldDue = todo.details.dueAt
            val newDue = if (oldDue != null) {
                oldDue + 86_400_000L
            } else {
                val zone = ZoneId.systemDefault()
                LocalDate.now(zone).plusDays(1).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
            }
            repository.update(todo.id, todo.version, todo.details.copy(dueAt = newDue))
        }
    }

    fun undo() {
        if (!idleOnList()) return
        val change = state.value.undo ?: return
        val token = change.undoToken ?: return
        runWrite(onFailure = { feedback(TodoFeedback.UNDO_FAILED) }) {
            when (repository.undo(change.todoId, token)) {
                is TodoMutation.Applied -> mutableState.update { it.copy(undo = null, feedback = TodoFeedback.UNDONE) }
                is Rejected -> mutableState.update { it.copy(undo = null, feedback = TodoFeedback.UNDO_STALE) }
            }
        }
    }

    fun dismissFeedback() = feedback(null)

    fun dismissUndo() {
        if (!state.value.busy) mutableState.update { it.copy(undo = null) }
    }

    private fun idleOnList(): Boolean = state.value.let { !it.busy && it.editor == null && it.pendingDelete == null }

    private fun mutateRow(mutate: suspend () -> TodoMutation) {
        if (!idleOnList()) return
        runWrite(onFailure = { feedback(TodoFeedback.WRITE_FAILED) }) {
            when (val result = mutate()) {
                is TodoMutation.Applied -> mutableState.update {
                    it.copy(undo = result.change.takeIf { change -> change.undoToken != null }, feedback = null)
                }
                Rejected.CONFLICT -> feedback(TodoFeedback.ROW_STALE)
                Rejected.NOT_FOUND -> feedback(TodoFeedback.ROW_MISSING)
                Rejected.NO_CHANGE -> feedback(TodoFeedback.NO_CHANGE)
                Rejected.ALREADY_UNDONE -> feedback(TodoFeedback.WRITE_FAILED)
            }
        }
    }

    private fun runWrite(onFailure: () -> Unit, write: suspend () -> Unit) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true, feedback = null) }
        viewModelScope.launch {
            try {
                write()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                onFailure()
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }

    private fun editorFeedback(feedback: TodoFeedback, stale: Boolean = false) = mutableState.update {
        it.copy(editor = it.editor?.copy(feedback = feedback, stale = stale))
    }

    private fun feedback(value: TodoFeedback?) = mutableState.update { it.copy(feedback = value) }
}
