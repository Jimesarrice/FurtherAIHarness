package dev.aiharness.device

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.R
import dev.aiharness.core.data.todo.TodoReminderAction
import dev.aiharness.core.data.todo.TodoReminderPlan
import dev.aiharness.core.data.todo.TodoReminderTicket
import dev.aiharness.core.data.todo.TodoReminders
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

@Singleton
class TodoReminderCoordinator internal constructor(
    private val context: Context,
    private val store: TodoReminders,
    private val nowMillis: () -> Long,
) {
    @Inject constructor(@ApplicationContext context: Context, store: TodoReminders) :
        this(context, store, System::currentTimeMillis)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val scheduled = mutableMapOf<String, TodoReminderTicket>()
    private val alarms get() = context.getSystemService(AlarmManager::class.java)
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    fun start() {
        scope.launch {
            safely { store.observeChanges().collect { safely { refresh() } } }
        }
    }

    fun onForeground() { scope.launch { safely { refresh() } } }

    internal suspend fun receive(intent: Intent) = mutex.withLock {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> sync(force = true)
            ALARM, COMPLETE, SNOOZE -> {
                val ticket = intent.ticket() ?: return@withLock
                val now = nowMillis()
                val epoch = epoch() ?: return@withLock
                val enabled = notificationsAllowed()
                if (intent.action == ALARM) {
                    if (scheduled[ticket.todoId] == ticket) scheduled.remove(ticket.todoId)
                    if (store.claim(ticket, now, epoch, enabled) && notificationsAllowed()) post(ticket)
                } else if (enabled && store.act(ticket, if (intent.action == COMPLETE) TodoReminderAction.COMPLETE else TodoReminderAction.SNOOZE, now, epoch)) {
                    notifications.cancel(tag(ticket.todoId), 0)
                }
                sync()
            }
            else -> Unit
        }
    }

    private suspend fun refresh() = mutex.withLock { sync() }

    private suspend fun sync(force: Boolean = false) {
        val epoch = epoch() ?: return // Don't accept callbacks whose boot/install identity cannot be checked.
        val plan = store.reconcile(nowMillis(), epoch, notificationsAllowed())
        applyOrdinaryPlan(plan, force)
        if (plan.invalidatedCancellations.isEmpty()) return

        for (request in plan.invalidatedCancellations) {
            cancelAlarm(request.todoId)
            notifications.cancel(tag(request.todoId), 0)
            store.acknowledgeCancellation(request)
        }
        // Read current deadlines after acknowledgment. Apply ordinary work from both passes;
        // invalidations first seen here stay durable for the next sync.
        applyOrdinaryPlan(store.reconcile(nowMillis(), epoch, notificationsAllowed()), force = false)
    }

    private fun cancelAlarm(id: String) {
        PendingIntent.getBroadcast(context, 0, intent(ALARM, id), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            ?.let { alarms.cancel(it); it.cancel() }
        scheduled.remove(id)
    }

    private fun applyOrdinaryPlan(plan: TodoReminderPlan, force: Boolean) {
        plan.cancelAlarms.forEach(::cancelAlarm)
        plan.cancelNotifications.forEach { notifications.cancel(tag(it), 0) }
        for (ticket in plan.future) {
            if (force || scheduled[ticket.todoId] != ticket) {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ticket.fireAt, pending(ALARM, ticket))
                scheduled[ticket.todoId] = ticket
            }
        }
    }

    private val installedAt by lazy {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }

    private fun epoch(): String? {
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        return if (boot >= 0 && installedAt > 0) "$boot:$installedAt" else null
    }

    private fun notificationsAllowed(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return false
        if (!notifications.areNotificationsEnabled()) return false
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.todo_reminder_channel), NotificationManager.IMPORTANCE_DEFAULT))
        return notifications.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun post(ticket: TodoReminderTicket) {
        // Even on an unlocked screen, never include a title/notes that may have come from a private source.
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(context.getString(R.string.todo_reminder_title))
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setOnlyAlertOnce(true)
            .addAction(0, context.getString(R.string.todo_reminder_complete), pending(COMPLETE, ticket))
            .addAction(0, context.getString(R.string.todo_reminder_snooze), pending(SNOOZE, ticket))
            .build()
        notifications.notify(tag(ticket.todoId), 0, notification)
    }

    private fun intent(action: String, id: String, token: String? = null) = Intent(context, TodoReminderReceiver::class.java)
        .setAction(action).setData(Uri.Builder().scheme("aih-todo").authority(context.packageName).appendPath(id)
            .apply { if (token != null) appendPath(token) }.build())

    private fun pending(action: String, ticket: TodoReminderTicket): PendingIntent = PendingIntent.getBroadcast(
        context, 0, intent(action, ticket.todoId, ticket.token.takeUnless { action == ALARM })
            .putExtra("token", ticket.token).putExtra("fire_at", ticket.fireAt),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun Intent.ticket(): TodoReminderTicket? {
        val uri = data ?: return null
        if (uri.scheme != "aih-todo" || uri.authority != context.packageName) return null
        val parts = uri.pathSegments
        val token = getStringExtra("token")?.takeIf(UUID_PATTERN::matches) ?: return null
        val id = parts.firstOrNull()?.takeIf(UUID_PATTERN::matches) ?: return null
        if (parts != if (action == ALARM) listOf(id) else listOf(id, token)) return null
        val at = getLongExtra("fire_at", 0L).takeIf { it > 0 } ?: return null
        return TodoReminderTicket(id, token, at)
    }

    private fun tag(id: String) = "todo-reminder:$id"

    private companion object {
        const val CHANNEL = "todo-reminders"
        const val ALARM = "dev.aiharness.todo.ALARM"
        const val COMPLETE = "dev.aiharness.todo.COMPLETE"
        const val SNOOZE = "dev.aiharness.todo.SNOOZE"
        val UUID_PATTERN = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}

/** Protected system broadcasts and explicit immutable intents only; no outside app can invoke it. */
@AndroidEntryPoint
class TodoReminderReceiver : BroadcastReceiver() {
    @Inject lateinit var coordinator: TodoReminderCoordinator

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeout(8_000) { safely { coordinator.receive(intent) } }
            } finally {
                pending.finish()
            }
        }
    }
}

private suspend fun safely(block: suspend () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        // No todo ID, title, or provider data in device logs.
        Log.w("AIH-Todo", "Reminder operation did not complete (${error.javaClass.simpleName})")
    }
}
