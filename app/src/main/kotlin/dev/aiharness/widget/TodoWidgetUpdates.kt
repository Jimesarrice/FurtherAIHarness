package dev.aiharness.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.data.todo.Todo
import dev.aiharness.core.data.todo.TodoRepository
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface TodoWidgetState {
    data class Loaded(val items: List<TodoWidgetItem>, val zone: ZoneId) : TodoWidgetState
    data object Unavailable : TodoWidgetState
}

internal suspend fun loadTodoWidget(
    zone: ZoneId,
    date: LocalDate = LocalDate.now(zone),
    read: suspend () -> List<Todo>,
): TodoWidgetState = try {
    withTimeoutOrNull(5_000) { TodoWidgetState.Loaded(projectTodayTodos(read(), date, zone), zone) }
        ?: TodoWidgetState.Unavailable
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    TodoWidgetState.Unavailable
}

/** Process-local refreshes only. The widget does not mutate the repository or schedule exact alarms. */
@Singleton
class TodoWidgetUpdates @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: TodoRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hosted = MutableStateFlow(false)
    private val publish = Mutex()

    internal fun start() {
        scope.launch {
            hosted.collectLatest { active ->
                if (active) {
                    flow { emitAll(repository.observeTodos()) }.retryWhen { cause, _ ->
                        if (cause !is Exception || cause is CancellationException) return@retryWhen false
                        refreshSafely()
                        delay(60_000)
                        true
                    }.collect { refreshSafely() }
                }
            }
        }
        refreshAsync()
    }

    internal fun refreshAsync(finish: () -> Unit = {}) {
        scope.launch {
            try {
                withTimeoutOrNull(8_000) { refreshSafely() }
            } finally {
                finish()
            }
        }
    }

    private suspend fun refreshSafely() = publish.withLock {
        try {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, TodoWidgetProvider::class.java))
            hosted.value = ids.isNotEmpty()
            if (ids.isEmpty()) return@withLock
            // Treat Room emissions as invalidations. Snapshot and publish in one serialized path,
            // so a foreground/system update cannot be overwritten by an older observer snapshot.
            val state = loadTodoWidget(ZoneId.systemDefault()) { repository.observeTodos().first() }
            manager.updateAppWidget(ids, renderTodoWidget(context, state))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            // The launcher/system service may be unavailable; try again on the next refresh.
        }
    }
}
