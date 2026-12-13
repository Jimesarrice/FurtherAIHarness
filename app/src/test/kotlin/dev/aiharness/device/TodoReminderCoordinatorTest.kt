package dev.aiharness.device

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.provider.Settings
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.di.DataModule
import dev.aiharness.core.data.todo.TodoDetails
import dev.aiharness.core.data.todo.TodoMutation
import dev.aiharness.core.data.todo.TodoRecurrenceAnchor
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class TodoReminderCoordinatorTest {
    @Test fun restoresOneTodoAlarmAndLeavesLegacyAlarmUntouched(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 11)
        @Suppress("DEPRECATION")
        val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
        packageInfo.lastUpdateTime = 1L
        shadowOf(app.packageManager).installPackage(packageInfo)
        val alarmManager = app.getSystemService(AlarmManager::class.java)
        val alarmShadow = shadowOf(alarmManager)
        val notificationManager = app.getSystemService(NotificationManager::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, AiHarnessDatabase::class.java).build()
        val legacy = PendingIntent.getBroadcast(app, 42, Intent(app, ToolAlarmReceiver::class.java).setAction("task:42"), PendingIntent.FLAG_IMMUTABLE)
        var now = System.currentTimeMillis()
        val dueAt = now + 60_000L
        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, dueAt + 60_000L, legacy)
        try {
            val repo = DataModule.todoRepository(db)
            val todo = repo.create(TodoDetails("Synthetic private title", note = "Synthetic private notes", dueAt = dueAt)).todo
            val coordinator = TodoReminderCoordinator(app, DataModule.todoReminders(db, repo)) { now }
            fun todoAlarm() = alarmShadow.scheduledAlarms.single { it.operation != legacy }
            coordinator.receive(Intent(Intent.ACTION_BOOT_COMPLETED))
            val old = Intent(shadowOf(todoAlarm().operation).savedIntent)
            assertEquals(dueAt, todoAlarm().triggerAtTime)
            assertEquals(TodoReminderReceiver::class.java.name, old.component?.className)
            assertTrue(checkNotNull(todoAlarm().operation).isImmutable)
            Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 12)
            coordinator.receive(Intent(Intent.ACTION_BOOT_COMPLETED))
            coordinator.receive(Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            coordinator.receive(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            assertEquals(2, alarmShadow.scheduledAlarms.size)
            val current = Intent(shadowOf(todoAlarm().operation).savedIntent)
            now = dueAt
            coordinator.receive(old)
            val tag = "todo-reminder:${todo.id}"
            val manager = shadowOf(notificationManager)
            assertNull(manager.getNotification(tag, 0))
            coordinator.receive(current)
            val notification = checkNotNull(manager.getNotification(tag, 0))
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertFalse(notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("Synthetic private"))
            assertEquals(2, notification.actions.size)
            assertTrue(notification.actions.all { it.actionIntent.isImmutable })
            coordinator.receive(current)
            val snooze = Intent(shadowOf(notification.actions[1].actionIntent).savedIntent)
            coordinator.receive(snooze)
            val snoozedAt = todoAlarm().triggerAtTime
            assertEquals(now + 3_600_000L, snoozedAt)
            coordinator.receive(snooze)
            assertEquals(snoozedAt, todoAlarm().triggerAtTime)
            assertEquals(dueAt, repo.get(todo.id)?.details?.dueAt)
            assertNull(manager.getNotification(tag, 0))
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            coordinator.receive(Intent(Intent.ACTION_TIME_CHANGED))
            assertEquals(listOf(legacy), alarmShadow.scheduledAlarms.map { it.operation })
        } finally {
            alarmManager.cancel(legacy)
            db.close()
        }
    }

    @Test fun completingARecurringNotificationRegistersExactlyOneNewAlarm(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 11)
        @Suppress("DEPRECATION")
        val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
        packageInfo.lastUpdateTime = 1L
        shadowOf(app.packageManager).installPackage(packageInfo)
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))
        val db = Room.inMemoryDatabaseBuilder(app, AiHarnessDatabase::class.java).build()
        var now = System.currentTimeMillis()
        val dueAt = now + 60_000L
        try {
            val repo = DataModule.todoRepository(db)
            val todo = repo.create(TodoDetails("Synthetic series", dueAt = dueAt, recurrenceRule = "FREQ=DAILY",
                recurrenceAnchor = TodoRecurrenceAnchor(dueAt, "UTC"))).todo
            val coordinator = TodoReminderCoordinator(app, DataModule.todoReminders(db, repo)) { now }
            val tag = "todo-reminder:${todo.id}"
            fun alarmIntent() = Intent(shadowOf(alarms.scheduledAlarms.single().operation).savedIntent)
            coordinator.receive(Intent(Intent.ACTION_BOOT_COMPLETED))
            val oldAlarm = alarmIntent()
            now = dueAt
            coordinator.receive(oldAlarm)
            val notification = checkNotNull(notifications.getNotification(tag, 0))
            val complete = Intent(shadowOf(notification.actions[0].actionIntent).savedIntent)
            coordinator.receive(complete)
            val nextDue = dueAt + 86_400_000L
            assertNull(notifications.getNotification(tag, 0))
            assertEquals(nextDue, alarms.scheduledAlarms.single().triggerAtTime)
            val newAlarm = alarmIntent()
            assertFalse(oldAlarm.getStringExtra("token") == newAlarm.getStringExtra("token"))
            coordinator.receive(complete)
            coordinator.receive(oldAlarm)
            assertEquals(todo.version + 1, repo.get(todo.id)?.version)
            assertEquals(nextDue, repo.get(todo.id)?.details?.dueAt)
            assertNull(repo.get(todo.id)?.completedAt)
            assertNull(notifications.getNotification(tag, 0))
            now = nextDue
            coordinator.receive(newAlarm)
            assertTrue(notifications.getNotification(tag, 0) != null)
        } finally {
            db.close()
        }
    }

    @Test fun discardedPlanIsRetriedByNewCoordinatorWithoutLosingOrdinaryWork(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 11)
        @Suppress("DEPRECATION")
        val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
        packageInfo.lastUpdateTime = 1L
        shadowOf(app.packageManager).installPackage(packageInfo)
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))
        val db = Room.inMemoryDatabaseBuilder(app, AiHarnessDatabase::class.java).build()
        var now = System.currentTimeMillis()
        val dueAt = now + 60_000L
        try {
            val repo = DataModule.todoRepository(db)
            val reminders = DataModule.todoReminders(db, repo)
            val series = repo.create(TodoDetails("Synthetic series", dueAt = dueAt, recurrenceRule = "FREQ=DAILY",
                recurrenceAnchor = TodoRecurrenceAnchor(dueAt, "UTC"))).todo
            val oneShot = repo.create(TodoDetails("Synthetic one-shot", dueAt = dueAt)).todo
            val obsolete = repo.create(TodoDetails("Synthetic obsolete", dueAt = dueAt + 30_000L)).todo
            val coordinator = TodoReminderCoordinator(app, reminders) { now }
            fun alarmIntent(id: String) = alarms.scheduledAlarms.map {
                Intent(shadowOf(it.operation).savedIntent)
            }.single { it.data?.lastPathSegment == id }
            fun notification(id: String) = notifications.getNotification("todo-reminder:$id", 0)

            coordinator.receive(Intent(Intent.ACTION_BOOT_COMPLETED))
            val oldAlarm = alarmIntent(series.id)
            now = dueAt
            coordinator.receive(oldAlarm)
            coordinator.receive(alarmIntent(oneShot.id))
            val oldNotification = checkNotNull(notification(series.id))
            val oldComplete = Intent(shadowOf(oldNotification.actions[0].actionIntent).savedIntent)
            val oldSnooze = Intent(shadowOf(oldNotification.actions[1].actionIntent).savedIntent)
            check(repo.complete(series.id, series.version) is TodoMutation.Applied)
            reminders.reconcile(now, "11:1", true) // Commit a plan but never apply it to Android.
            checkNotNull(notification(series.id))
            checkNotNull(notification(oneShot.id))
            alarmIntent(obsolete.id) // Still registered before the ordinary plan is applied.
            check(repo.softDelete(oneShot.id, oneShot.version) is TodoMutation.Applied)
            check(repo.softDelete(obsolete.id, obsolete.version) is TodoMutation.Applied)
            val soon = repo.create(TodoDetails("Synthetic soon", dueAt = dueAt + 1L)).todo

            // The unrelated deadline crosses between the two reads: keep the valid one-shot
            // alarm from the first pass, even though the second no longer returns it as future.
            var reads = 0
            val restarted = TodoReminderCoordinator(app, reminders) { dueAt + (reads++).toLong() }
            restarted.receive(Intent(Intent.ACTION_BOOT_COMPLETED))
            assertNull(notification(series.id))
            assertNull(notification(oneShot.id))
            val nextDue = dueAt + 86_400_000L
            assertEquals(listOf(dueAt + 1, nextDue), alarms.scheduledAlarms.map { it.triggerAtTime }.sorted())
            val nextAlarm = alarmIntent(series.id)
            assertEquals(nextDue, nextAlarm.getLongExtra("fire_at", 0))
            assertFalse(oldAlarm.getStringExtra("token") == nextAlarm.getStringExtra("token"))

            restarted.receive(oldComplete)
            restarted.receive(oldSnooze)
            restarted.receive(oldAlarm)
            assertEquals(series.version + 1, repo.get(series.id)?.version)
            assertEquals(nextDue, repo.get(series.id)?.details?.dueAt)
            assertNull(notification(series.id))
            assertEquals(listOf(dueAt + 1, nextDue), alarms.scheduledAlarms.map { it.triggerAtTime }.sorted())
            restarted.receive(alarmIntent(soon.id))
            checkNotNull(notification(soon.id))
            assertEquals(nextDue, alarms.scheduledAlarms.single().triggerAtTime)
        } finally {
            db.close()
        }
    }
}
