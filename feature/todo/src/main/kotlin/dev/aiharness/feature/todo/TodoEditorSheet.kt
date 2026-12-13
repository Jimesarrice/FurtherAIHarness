package dev.aiharness.feature.todo

import android.app.TimePickerDialog
import android.text.format.DateFormat as AndroidDateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.core.os.ConfigurationCompat
import dev.aiharness.core.data.todo.TodoPriority
import dev.aiharness.core.data.todo.TodoSubtask
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppDialog
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import java.text.DateFormat
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class TodoDeadlineZone(val zone: ZoneId, val inlineZoneId: String?, val pickerZoneId: String?)

internal fun TodoEditor.deadlineZone(deviceZone: ZoneId): TodoDeadlineZone {
    val draft = repeat
    val zone = draft.zone ?: deviceZone
    val nonDeviceZoneId = zone.takeUnless { it == deviceZone }?.id
    // An active repeat with a deadline already shows its fixed zone in Repeat Settings.
    val showRepeatZone = details.dueAt != null && draft.mode != TodoRepeatMode.NONE
    return TodoDeadlineZone(zone, if (showRepeatZone) null else nonDeviceZoneId, nonDeviceZoneId)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TodoEditorSheet(editor: TodoEditor, busy: Boolean, day: TodoDay, viewModel: TodoViewModel) {
    val details = editor.details
    val due = details.dueAt
    val deadlineZone = editor.deadlineZone(day.zone)
    val zone = deadlineZone.zone
    val dates = rememberTodoDates(zone)
    val initial = due?.let { Instant.ofEpochMilli(it).atZone(zone) }
    var choosingDate by rememberSaveable { mutableStateOf(false) }
    var chosenDate by rememberSaveable { mutableStateOf<Long?>(null) }
    var timeSkipped by rememberSaveable { mutableStateOf(false) }

    val sheetFocus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // Read inside the sheet window below: the activity window may not receive the sheet's IME insets.
    var currentImeVisible by remember { mutableStateOf(false) }

    AppSheet(
        onDismissRequest = viewModel::closeEditor,
        title = stringResource(if (editor.base == null) R.string.todo_new else R.string.todo_edit_title),
        confirmDismiss = {
            // The first Back with the keyboard open only hides the keyboard; unsaved input needs confirmation.
            if (currentImeVisible) {
                keyboard?.hide()
                sheetFocus.clearFocus()
                false
            } else viewModel.confirmCloseEditor()
        },
    ) {
        val imeVisible = WindowInsets.isImeVisible
        SideEffect { currentImeVisible = imeVisible }
        val focus = LocalFocusManager.current
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
        ) {
            if (editor.feedback != null) FeedbackText(stringResource(editor.feedback.stringRes()))
            if (editor.stale) TodoTextAction(R.string.todo_reload, !busy, viewModel::reloadEditor)
            AppTextField(
                value = details.title,
                onValueChange = { title -> viewModel.editDetails { it.copy(title = title) } },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
                label = { Text(stringResource(R.string.todo_title)) },
                singleLine = true,
            )
            AppTextField(
                value = details.note,
                onValueChange = { note -> viewModel.editDetails { it.copy(note = note) } },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
                label = { Text(stringResource(R.string.todo_note)) },
                minLines = 2,
                maxLines = 5,
            )
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
                Text(stringResource(R.string.todo_deadline), style = AppType.Headline)
                Text(
                    if (due == null) stringResource(R.string.todo_no_deadline) else dates.dateTime(due),
                    style = AppType.Body,
                    color = AppTheme.extendedColors.secondaryLabel,
                )
                deadlineZone.inlineZoneId?.let { zoneId ->
                    Text(
                        stringResource(R.string.todo_deadline_zone, zoneId),
                        style = AppType.Footnote,
                        color = AppTheme.extendedColors.secondaryLabel,
                    )
                }
                if (timeSkipped) FeedbackText(stringResource(R.string.todo_time_skipped))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                    TodoTextAction(if (due == null) R.string.todo_set_deadline else R.string.todo_change_deadline, !busy) {
                        focus.clearFocus()
                        choosingDate = true
                    }
                    if (due != null) TodoTextAction(R.string.todo_clear_deadline, !busy) {
                        timeSkipped = false
                        viewModel.editDetails { it.copy(dueAt = null) }
                    }
                }
            }
            RepeatSettings(editor, busy, day.zone, viewModel)
            Column {
                Text(stringResource(R.string.todo_priority), style = AppType.Headline)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                    TodoPriority.entries.forEach { priority ->
                        FilterChip(
                            selected = priority == details.priority,
                            onClick = { viewModel.editDetails { it.copy(priority = priority) } },
                            label = { Text(stringResource(priority.priorityRes())) },
                            modifier = Modifier.heightIn(min = Tokens.minTouchTarget),
                            enabled = !busy,
                        )
                    }
                }
            }
            TagsSection(details.tags, busy, viewModel::addTag, viewModel::removeTag)
            SubtasksSection(details.subtasks, busy, viewModel::addSubtask, viewModel::toggleSubtask, viewModel::removeSubtask)
            Text(stringResource(details.source.sourceRes()), style = AppType.Footnote, color = AppTheme.extendedColors.secondaryLabel)
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm, Alignment.End),
            ) {
                TodoTextAction(R.string.todo_cancel, !busy) { if (viewModel.confirmCloseEditor()) viewModel.closeEditor() }
                AppButton(
                    stringResource(R.string.todo_save), viewModel::save, AppButtonStyle.Filled,
                    enabled = !busy && editor.canSave,
                )
            }
        }
        // Keep picker windows in the sheet's composition, including in reduced-motion mode.
        if (choosingDate) {
            DeadlineDatePicker(initial?.toLocalDate() ?: if (zone == day.zone) day.date else LocalDate.now(zone), dismiss = { choosingDate = false }) {
                choosingDate = false
                chosenDate = it
            }
        }
        chosenDate?.let { encoded ->
            val title = deadlineZone.pickerZoneId?.let { stringResource(R.string.todo_pick_time_in_zone, it) }
            DeadlineTimePicker(initial?.toLocalTime() ?: LocalTime.of(9, 0), title, dismiss = { chosenDate = null }) { time ->
                val deadline = resolveDeadline(pickerLocalDate(encoded), time, zone, due)
                timeSkipped = deadline == null
                if (deadline != null) viewModel.editDetails { it.copy(dueAt = deadline) }
            }
        }
        if (editor.discardPending) {
            AppDialog(
                title = stringResource(R.string.todo_discard_title),
                text = stringResource(R.string.todo_discard_body),
                confirmLabel = stringResource(R.string.todo_discard_confirm),
                confirmStyle = AppButtonStyle.Destructive,
                confirm = viewModel::discardEditor,
                dismiss = viewModel::keepEditing,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagsSection(tags: List<String>, busy: Boolean, addTag: (String) -> Unit, removeTag: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
        Text(stringResource(R.string.todo_tags), style = AppType.Headline)
        if (tags.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                tags.forEach { tag ->
                    FilterChip(
                        selected = true,
                        onClick = { removeTag(tag) },
                        label = { Text(tag) },
                        modifier = Modifier.heightIn(min = Tokens.minTouchTarget),
                        enabled = !busy,
                    )
                }
            }
        }
        TodoItemInput(R.string.todo_tag_hint, R.string.todo_add_tag, !busy && tags.size < TODO_TAG_LIMIT, addTag)
    }
}

@Composable
private fun SubtasksSection(
    subtasks: List<TodoSubtask>,
    busy: Boolean,
    addSubtask: (String) -> Unit,
    toggleSubtask: (Int) -> Unit,
    removeSubtask: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
        Text(stringResource(R.string.todo_subtasks), style = AppType.Headline)
        subtasks.forEachIndexed { index, subtask ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = subtask.completed,
                    onCheckedChange = { toggleSubtask(index) },
                    enabled = !busy,
                    modifier = Modifier.semantics { contentDescription = subtask.title },
                )
                Text(subtask.title, Modifier.weight(1f).clearAndSetSemantics {}, style = AppType.Body)
                val deleteLabel = stringResource(R.string.todo_subtask_delete)
                IconButton(onClick = { removeSubtask(index) }, enabled = !busy) {
                    Text("×", Modifier.clearAndSetSemantics { contentDescription = deleteLabel }, style = AppType.Title3)
                }
            }
        }
        TodoItemInput(R.string.todo_subtask_hint, R.string.todo_add_subtask, !busy && subtasks.size < TODO_SUBTASK_LIMIT, addSubtask)
    }
}

@Composable
private fun TodoItemInput(hint: Int, addLabel: Int, enabled: Boolean, onAdd: (String) -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    val canAdd = enabled && input.isNotBlank()
    val submit = {
        if (canAdd) {
            onAdd(input)
            input = ""
        }
    }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppTextField(
            value = input,
            onValueChange = { input = it },
            modifier = Modifier.weight(1f),
            enabled = enabled,
            label = { Text(stringResource(hint)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
        )
        TodoTextAction(addLabel, canAdd, submit)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RepeatSettings(editor: TodoEditor, busy: Boolean, defaultZone: ZoneId, viewModel: TodoViewModel) {
    val repeat = editor.repeat
    val hasDeadline = editor.details.dueAt != null
    Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
        Text(stringResource(R.string.todo_repeat), style = AppType.Headline)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
            TodoRepeatMode.entries.filter { it != TodoRepeatMode.CUSTOM }.forEach { mode ->
                FilterChip(
                    selected = mode == if (hasDeadline) repeat.mode else TodoRepeatMode.NONE,
                    onClick = { viewModel.selectRepeat(mode, defaultZone) },
                    label = { Text(stringResource(mode.labelRes())) },
                    modifier = Modifier.heightIn(min = Tokens.minTouchTarget),
                    enabled = !busy && hasDeadline,
                )
            }
        }
        if (!hasDeadline) {
            RepeatCaption(R.string.todo_repeat_requires_deadline)
        } else if (repeat.mode != TodoRepeatMode.NONE) {
            if (repeat.mode == TodoRepeatMode.CUSTOM) {
                RepeatCaption(R.string.todo_repeat_custom)
            } else {
                AppTextField(
                    value = repeat.interval,
                    onValueChange = viewModel::editRepeatInterval,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                    label = { Text(stringResource(repeat.mode.intervalRes())) },
                    supportingText = { Text(stringResource(R.string.todo_repeat_interval_range)) },
                    isError = repeat.intervalValue == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
                if (repeat.mode == TodoRepeatMode.WEEKLY) {
                    RepeatCaption(R.string.todo_repeat_weekdays)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                        DayOfWeek.entries.forEach { day ->
                            FilterChip(
                                selected = day in repeat.byDay,
                                onClick = { viewModel.toggleByDay(day) },
                                label = { Text(stringResource(day.weekdayRes())) },
                                modifier = Modifier.heightIn(min = Tokens.minTouchTarget),
                                enabled = !busy && hasDeadline,
                            )
                        }
                    }
                    if (editor.repeatWeekdayMismatch) {
                        Text(
                            stringResource(R.string.todo_repeat_byday_mismatch),
                            style = AppType.Footnote,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
            repeat.zone?.let {
                Text(stringResource(R.string.todo_repeat_zone, it.id), style = AppType.Footnote, color = AppTheme.extendedColors.secondaryLabel)
            }
            RepeatCaption(R.string.todo_repeat_on_complete)
        }
    }
}

@Composable
private fun RepeatCaption(label: Int) {
    Text(stringResource(label), style = AppType.Footnote, color = AppTheme.extendedColors.secondaryLabel)
}

private fun DayOfWeek.weekdayRes() = when (this) {
    DayOfWeek.MONDAY -> R.string.todo_weekday_mo
    DayOfWeek.TUESDAY -> R.string.todo_weekday_tu
    DayOfWeek.WEDNESDAY -> R.string.todo_weekday_we
    DayOfWeek.THURSDAY -> R.string.todo_weekday_th
    DayOfWeek.FRIDAY -> R.string.todo_weekday_fr
    DayOfWeek.SATURDAY -> R.string.todo_weekday_sa
    DayOfWeek.SUNDAY -> R.string.todo_weekday_su
}

private fun TodoRepeatMode.labelRes() = when (this) {
    TodoRepeatMode.NONE -> R.string.todo_repeat_never
    TodoRepeatMode.DAILY -> R.string.todo_repeat_daily
    TodoRepeatMode.WEEKLY -> R.string.todo_repeat_weekly
    TodoRepeatMode.MONTHLY -> R.string.todo_repeat_monthly
    TodoRepeatMode.CUSTOM -> R.string.todo_repeat_custom
}

private fun TodoRepeatMode.intervalRes() = when (this) {
    TodoRepeatMode.DAILY -> R.string.todo_repeat_interval_days
    TodoRepeatMode.WEEKLY -> R.string.todo_repeat_interval_weeks
    TodoRepeatMode.MONTHLY -> R.string.todo_repeat_interval_months
    else -> error("Only simple recurrence modes have an editable interval")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeadlineDatePicker(date: LocalDate, dismiss: () -> Unit, next: (Long) -> Unit) {
    // Clamp only the picker's initial month to its supported range; leave stored deadlines untouched.
    val yearRange = androidx.compose.material3.DatePickerDefaults.YearRange
    val initial = date.withYear(date.year.coerceIn(yearRange.first, yearRange.last)).toPickerMillis()
    val state = rememberDatePickerState(initialSelectedDateMillis = initial)
    DatePickerDialog(
        onDismissRequest = dismiss,
        confirmButton = {
            TextButton(
                onClick = { state.selectedDateMillis?.let(next) },
                enabled = state.selectedDateMillis != null,
            ) { Text(stringResource(R.string.todo_pick_time)) }
        },
        dismissButton = { TodoTextAction(R.string.todo_cancel, onClick = dismiss) },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) { DatePicker(state) }
    }
}

@Composable
private fun DeadlineTimePicker(time: LocalTime, title: String?, dismiss: () -> Unit, onPick: (LocalTime) -> Unit) {
    val context = LocalContext.current
    val currentOnPick by rememberUpdatedState(onPick)
    val currentDismiss by rememberUpdatedState(dismiss)
    DisposableEffect(context, time, title) {
        val dialog = TimePickerDialog(context, { _, hour, minute -> currentOnPick(LocalTime.of(hour, minute)) },
            time.hour, time.minute, AndroidDateFormat.is24HourFormat(context))
        if (title != null) dialog.setTitle(title)
        dialog.setOnDismissListener { currentDismiss() }
        dialog.show()
        onDispose {
            dialog.setOnDismissListener(null)
            dialog.dismiss()
        }
    }
}

internal class TodoDates(
    private val date: DateFormat,
    private val time: DateFormat,
) {
    @Composable
    fun dateTime(millis: Long): String {
        val instant = Date(millis)
        return stringResource(R.string.todo_date_time, date.format(instant), time.format(instant))
    }
}

@Composable
internal fun rememberTodoDates(zone: ZoneId): TodoDates {
    val context = LocalContext.current
    val locale = ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.getDefault()
    val use24Hour = AndroidDateFormat.is24HourFormat(context)
    return remember(context, locale, use24Hour, zone) {
        val timeZone = TimeZone.getTimeZone(zone)
        TodoDates(
            DateFormat.getDateInstance(DateFormat.MEDIUM, locale).apply { this.timeZone = timeZone },
            AndroidDateFormat.getTimeFormat(context).apply { this.timeZone = timeZone },
        )
    }
}
