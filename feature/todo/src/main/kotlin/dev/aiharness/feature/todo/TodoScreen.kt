package dev.aiharness.feature.todo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxState
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.data.todo.Todo
import dev.aiharness.core.data.todo.TodoAction
import dev.aiharness.core.data.todo.TodoPriority
import dev.aiharness.core.data.todo.TodoSource
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppDialog
import dev.aiharness.core.ui.components.SegmentedControl
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.LightColors
import dev.aiharness.core.ui.theme.LightExtendedColors
import dev.aiharness.core.ui.theme.Tokens

private val TodoSwipeActionWidth = 72.dp
private const val TodoSwipeThreshold = 0.4f

/** The host provides the title bar, navigation and system insets. */
@Composable
fun TodoScreen() {
    val viewModel: TodoViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    var section by rememberSaveable { mutableStateOf(TodoSection.TODAY) }
    var inTrash by rememberSaveable { mutableStateOf(false) }
    val day = rememberTodoDay()
    val dates = rememberTodoDates(day.zone)
    val feed = if (inTrash) state.trash else state.tasks
    val rows = remember(feed, inTrash, section, day) {
        val loaded = (feed as? TodoFeed.Loaded)?.rows.orEmpty()
        if (inTrash) loaded else day.visible(loaded, section)
    }

    BackHandler(enabled = inTrash && state.editor == null && state.pendingDelete == null) { inTrash = false }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            key(inTrash, section) {
                LazyColumn(
                    Modifier.weight(1f).widthIn(max = 680.dp).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = Tokens.spaceLg, vertical = Tokens.spaceMd),
                ) {
                    item {
                        if (!inTrash) {
                            SegmentedControl(
                                options = TodoSection.entries.map { stringResource(it.labelRes()) },
                                selectedIndex = section.ordinal,
                                onSelect = { section = TodoSection.entries[it] },
                                tag = "todo-segments",
                            )
                        }
                        FlowRow(
                            Modifier.fillMaxWidth().padding(top = Tokens.spaceSm, bottom = Tokens.spaceSm),
                            horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm, Alignment.End),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (inTrash) {
                                Text(
                                    stringResource(R.string.todo_trash),
                                    Modifier.weight(1f).semantics { heading() },
                                    style = AppType.Title2,
                                )
                                TodoTextAction(R.string.todo_back_to_tasks) { inTrash = false }
                            } else {
                                TodoTextAction(R.string.todo_trash) { inTrash = true }
                                AppButton(
                                    stringResource(R.string.todo_new), { viewModel.openEditor() },
                                    AppButtonStyle.Filled, enabled = !state.busy,
                                )
                            }
                        }
                        HorizontalDivider(color = AppTheme.extendedColors.separator)
                    }
                    when (feed) {
                        TodoFeed.Loading -> item {
                            CircularProgressIndicator(Modifier.padding(Tokens.spaceLg))
                        }
                        TodoFeed.Failed -> item {
                            Column(Modifier.padding(vertical = Tokens.spaceLg)) {
                                FeedbackText(stringResource(R.string.todo_load_failed))
                                TodoTextAction(R.string.todo_retry) { viewModel.retryFeed(inTrash) }
                            }
                        }
                        is TodoFeed.Loaded -> {
                            if (rows.isEmpty()) item {
                                Text(
                                    stringResource(if (inTrash) R.string.todo_empty_trash else section.emptyRes()),
                                    Modifier.padding(vertical = Tokens.spaceXl),
                                    style = AppType.Body,
                                    color = AppTheme.extendedColors.secondaryLabel,
                                )
                            }
                            items(rows, key = { it.id }) { todo ->
                                TodoRow(
                                    todo = todo,
                                    inTrash = inTrash,
                                    enabled = !state.busy,
                                    day = day,
                                    dates = dates,
                                    onEdit = { viewModel.openEditor(todo) },
                                    onComplete = { viewModel.complete(todo) },
                                    onDelete = { viewModel.requestDelete(todo) },
                                    onPostpone = { viewModel.postpone(todo) },
                                    onRestore = { viewModel.restore(todo) },
                                )
                            }
                        }
                    }
                }
            }

            state.feedback?.let { feedback ->
                MessageBar(
                    message = stringResource(feedback.stringRes()),
                    error = feedback != TodoFeedback.UNDONE,
                    onDismiss = viewModel::dismissFeedback,
                )
            }
            state.undo?.let { change ->
                MessageBar(
                    message = stringResource(if (change.recurrenceAdvanced) R.string.todo_recurrence_advanced else change.action.resultRes()),
                    onUndo = viewModel::undo,
                    onDismiss = viewModel::dismissUndo,
                    enabled = !state.busy,
                )
            }
        }
    }

    state.editor?.let { editor ->
        TodoEditorSheet(editor, state.busy, day, viewModel)
    }
    state.pendingDelete?.let { todo ->
        AppDialog(
            title = stringResource(R.string.todo_confirm_trash_title),
            text = stringResource(R.string.todo_confirm_trash_body, todo.details.title),
            confirmLabel = stringResource(R.string.todo_move_to_trash),
            confirmStyle = AppButtonStyle.Destructive,
            confirm = viewModel::confirmDelete,
            dismiss = viewModel::cancelDelete,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("DEPRECATION") // This overload can reject dismissal and settle back to the original anchor.
@Composable
internal fun TodoRow(
    todo: Todo,
    inTrash: Boolean,
    enabled: Boolean,
    day: TodoDay,
    dates: TodoDates,
    onEdit: () -> Unit,
    onComplete: () -> Unit,
    onDelete: () -> Unit,
    onPostpone: () -> Unit,
    onRestore: () -> Unit,
) {
    val canComplete = !inTrash && todo.completedAt == null
    val primaryAction by rememberUpdatedState(when {
        inTrash -> onRestore
        canComplete -> onComplete
        else -> onDelete
    })
    val swipeEnabled by rememberUpdatedState(enabled)
    var actionsRevealed by remember(enabled, canComplete, inTrash) { mutableStateOf(false) }
    var releasedPastThreshold by remember { mutableStateOf(false) }
    val dismissState = rememberSwipeToDismissBoxState(
        positionalThreshold = { totalDistance -> totalDistance * TodoSwipeThreshold },
        confirmValueChange = { value ->
            // Material can also ask for confirmation while the finger is still dragging.
            if (value == SwipeToDismissBoxValue.EndToStart && releasedPastThreshold) {
                releasedPastThreshold = false
                if (swipeEnabled) primaryAction()
            }
            false // Veto the dismiss; Material returns the state to Settled (Default).
        },
    )
    SwipeToDismissBox(
        state = dismissState,
        modifier = Modifier.fillMaxWidth().clipToBounds().testTag("todo-row-${todo.id}")
            .pointerInput(dismissState, enabled, canComplete, inTrash) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    releasedPastThreshold = false
                    val startOffset = dismissState.leftSwipeOffset()
                    var pressed: Boolean
                    do {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                        pressed = change?.pressed == true
                        if (change?.changedToUp() == true) {
                            val offset = dismissState.leftSwipeOffset()
                            if (startOffset - offset >= viewConfiguration.touchSlop) {
                                releasedPastThreshold = -offset >= size.width * TodoSwipeThreshold
                                actionsRevealed = !releasedPastThreshold
                            }
                        }
                    } while (pressed)
                }
            },
        enableDismissFromStartToEnd = false,
        gesturesEnabled = enabled,
        backgroundContent = {
            if (actionsRevealed || dismissState.dismissDirection == SwipeToDismissBoxValue.EndToStart) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.End) {
                    if (inTrash) {
                        TodoSwipeAction(R.string.todo_restore, R.string.todo_swipe_restore, LightColors.primary, enabled) {
                            actionsRevealed = false
                            onRestore()
                        }
                    } else {
                        if (canComplete) {
                            TodoSwipeAction(R.string.todo_swipe_complete_label, R.string.todo_swipe_complete, LightExtendedColors.success, enabled) {
                                actionsRevealed = false
                                onComplete()
                            }
                            TodoSwipeAction(R.string.todo_swipe_postpone_label, R.string.todo_swipe_postpone, MaterialTheme.colorScheme.tertiary, enabled) {
                                onPostpone()
                                actionsRevealed = false
                            }
                        }
                        TodoSwipeAction(R.string.todo_swipe_delete_label, R.string.todo_swipe_delete, LightExtendedColors.destructive, enabled) {
                            actionsRevealed = false
                            onDelete()
                        }
                    }
                }
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().offset {
                // A short swipe keeps the buttons tappable after Material settles back to zero.
                val width = TodoSwipeActionWidth.roundToPx() * if (canComplete) 3 else 1
                val extra = if (actionsRevealed) (width + dismissState.leftSwipeOffset().toInt()).coerceAtLeast(0) else 0
                IntOffset(-extra, 0)
            }.background(MaterialTheme.colorScheme.surface),
        ) {
            TodoRowContent(todo, inTrash, enabled, day, dates, onEdit, onComplete, onDelete, onRestore)
        }
    }
}

private fun SwipeToDismissBoxState.leftSwipeOffset(): Float =
    if (dismissDirection == SwipeToDismissBoxValue.EndToStart) requireOffset() else 0f

@Composable
private fun TodoSwipeAction(
    labelRes: Int,
    descriptionRes: Int,
    color: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val description = stringResource(descriptionRes)
    Box(
        Modifier.width(TodoSwipeActionWidth).fillMaxHeight().background(color)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(stringResource(labelRes), color = Color.White, style = AppType.Footnote)
    }
}

@Composable
private fun TodoRowContent(
    todo: Todo,
    inTrash: Boolean,
    enabled: Boolean,
    day: TodoDay,
    dates: TodoDates,
    onEdit: () -> Unit,
    onComplete: () -> Unit,
    onDelete: () -> Unit,
    onRestore: () -> Unit,
) {
    val details = todo.details
    val colors = AppTheme.extendedColors
    val due = details.dueAt
    val overdue = due != null && todo.completedAt == null && !inTrash && day.dateOf(due) < day.date
    val deadline = if (due == null) stringResource(R.string.todo_no_deadline) else stringResource(
        if (overdue) R.string.todo_overdue_at else R.string.todo_due_at, dates.dateTime(due),
    )
    Column(Modifier.padding(top = Tokens.spaceLg), verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
        Text(
            deadline,
            style = if (due == null) AppType.Footnote else AppType.Callout,
            color = when {
                overdue -> MaterialTheme.colorScheme.error
                due == null -> colors.secondaryLabel
                else -> MaterialTheme.colorScheme.primary
            },
        )
        Text(details.title, Modifier.semantics { heading() }, style = AppType.Headline, color = colors.label)
        if (details.note.isNotBlank()) {
            Text(details.note, style = AppType.Subhead, color = colors.secondaryLabel, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
        ) {
            Text(stringResource(details.source.sourceRes()), style = AppType.Footnote, color = colors.secondaryLabel)
            Text(
                stringResource(R.string.todo_priority_value, stringResource(details.priority.priorityRes())),
                style = AppType.Footnote,
                color = colors.secondaryLabel,
            )
            if (todo.completedAt != null) {
                Text(stringResource(R.string.todo_done), style = AppType.Footnote, color = colors.success)
            }
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Tokens.spaceXs, Alignment.End),
        ) {
            if (inTrash) {
                TodoTextAction(R.string.todo_restore, enabled, onRestore)
            } else {
                if (todo.completedAt == null) TodoTextAction(R.string.todo_complete, enabled, onComplete)
                TodoTextAction(R.string.todo_edit, enabled, onEdit)
                TodoTextAction(R.string.todo_move_to_trash, enabled, onDelete)
            }
        }
    }
    HorizontalDivider(color = colors.separator)
}

@Composable
internal fun TodoTextAction(labelRes: Int, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick, enabled = enabled, modifier = Modifier.heightIn(min = Tokens.minTouchTarget)) {
        Text(stringResource(labelRes))
    }
}

@Composable
internal fun FeedbackText(message: String, error: Boolean = true) {
    Text(
        message,
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = AppType.Subhead,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
private fun MessageBar(
    message: String,
    onDismiss: () -> Unit,
    error: Boolean = false,
    onUndo: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    Surface(Modifier.widthIn(max = 680.dp).fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            HorizontalDivider(color = AppTheme.extendedColors.separator)
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg),
                horizontalArrangement = Arrangement.spacedBy(Tokens.spaceXs, Alignment.End),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    message,
                    Modifier.weight(1f).padding(vertical = Tokens.spaceSm).semantics { liveRegion = LiveRegionMode.Polite },
                    style = AppType.Subhead,
                    color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
                if (onUndo != null) TodoTextAction(R.string.todo_undo, enabled, onUndo)
                TodoTextAction(R.string.todo_dismiss, enabled, onDismiss)
            }
        }
    }
}

@Composable
private fun rememberTodoDay(): TodoDay {
    val context = LocalContext.current
    var day by remember { mutableStateOf(TodoDay.current()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { day = TodoDay.current() }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { day = TodoDay.current() }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    return day
}

private fun TodoSection.labelRes() = when (this) {
    TodoSection.TODAY -> R.string.todo_today
    TodoSection.PLANNED -> R.string.todo_planned
    TodoSection.OPEN -> R.string.todo_open
    TodoSection.DONE -> R.string.todo_done
}

private fun TodoSection.emptyRes() = when (this) {
    TodoSection.TODAY -> R.string.todo_empty_today
    TodoSection.PLANNED -> R.string.todo_empty_planned
    TodoSection.OPEN -> R.string.todo_empty_open
    TodoSection.DONE -> R.string.todo_empty_done
}

internal fun TodoSource.sourceRes() = when (this) {
    TodoSource.MANUAL -> R.string.todo_source_manual
    TodoSource.MEETING -> R.string.todo_source_meeting
    TodoSource.MAIL -> R.string.todo_source_mail
    TodoSource.NOTIFICATION -> R.string.todo_source_notification
}

internal fun TodoPriority.priorityRes() = when (this) {
    TodoPriority.LOW -> R.string.todo_priority_low
    TodoPriority.NORMAL -> R.string.todo_priority_normal
    TodoPriority.HIGH -> R.string.todo_priority_high
}

internal fun TodoFeedback.stringRes() = when (this) {
    TodoFeedback.WRITE_FAILED -> R.string.todo_write_failed
    TodoFeedback.EDIT_STALE -> R.string.todo_edit_stale
    TodoFeedback.ROW_STALE -> R.string.todo_row_stale
    TodoFeedback.ROW_MISSING -> R.string.todo_row_missing
    TodoFeedback.NO_CHANGE -> R.string.todo_no_change
    TodoFeedback.RELOAD_FAILED -> R.string.todo_reload_failed
    TodoFeedback.UNDO_FAILED -> R.string.todo_undo_failed
    TodoFeedback.UNDO_STALE -> R.string.todo_undo_stale
    TodoFeedback.UNDONE -> R.string.todo_undone
    TodoFeedback.INVALID_RECURRENCE -> R.string.todo_recurrence_invalid
}

private fun TodoAction.resultRes() = when (this) {
    TodoAction.CREATE -> R.string.todo_created
    TodoAction.UPDATE -> R.string.todo_updated
    TodoAction.COMPLETE -> R.string.todo_completed
    TodoAction.DELETE -> R.string.todo_trashed
    TodoAction.RESTORE -> R.string.todo_restored
    TodoAction.UNDO -> R.string.todo_undone
}
