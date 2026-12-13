package dev.aiharness.device

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.os.Build
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.BuildConfig
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.device.video.VideoStudioEntryPoint
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SystemToolsBatch1DeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val broker = CapabilityBroker(app)
    private val tools by lazy { SystemTools(app, broker).definitions(SafeFileSystem(File(app.cacheDir, "batch1-test"))).associateBy { it.name } }

    @Before fun grantPermissions() {
        val permissions = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR) +
            if (BuildConfig.SIDELOAD) listOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_SMS) else emptyList()
        if (Build.VERSION.SDK_INT >= 28) {
            // 某些系统禁止向非默认处理应用授予受限权限；各测试分别检查相应授权。
            for (permission in permissions) {
                runCatching { instrumentation.uiAutomation.grantRuntimePermission(app.packageName, permission) }
            }
        }
    }

    @Test fun calendarChildrenAndDeletedEventCanBeRestoredInTemporaryLocalCalendar() = runBlocking {
        assumeTrue("需要日历权限", broker.granted("calendar"))
        val resolver = app.contentResolver
        val account = "aiharness-test-${UUID.randomUUID()}"
        fun asSyncAdapter(uri: android.net.Uri) = uri.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, account)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            .build()
        val calendar = requireNotNull(resolver.insert(asSyncAdapter(Calendars.CONTENT_URI), ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, account)
            put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.NAME, account)
            put(Calendars.CALENDAR_DISPLAY_NAME, "AIHarness 临时日历")
            put(Calendars.OWNER_ACCOUNT, account)
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.CALENDAR_TIME_ZONE, "UTC")
        }))
        val calendarId = ContentUris.parseId(calendar)
        val prefs = app.getSharedPreferences("scheduled-tools", 0)
        val tokens = mutableListOf<String>()
        fun remember(result: String): String = requireNotNull(Regex("undo_token=([a-f0-9-]{36})").find(result)).groupValues[1].also { tokens += it }
        suspend fun undo(result: String): String = call("system_undo", """{"undo_token":"${remember(result)}"}""")
        fun id(result: String, key: String): Long = requireNotNull(Regex("\\b$key=(\\d+)").find(result)).groupValues[1].toLong()
        suspend fun list(name: String, event: Long): JsonArray =
            json(call(name, """{"action":"list","event_id":$event}""")).getValue("items").jsonArray
        try {
            val title = "临时工具测试"
            val start = 1_900_000_000_000L
            val end = start + 3_600_000L
            val insert = call("calendar_insert", """{"calendar_id":$calendarId,"title":"$title","start":$start,"end":$end}""")
            remember(insert)
            val event = ContentUris.parseId(android.net.Uri.parse(insert.substringBefore('\n').substringAfterLast(' ')))
            val r = "calendar_reminder"
            val a = "calendar_attendees"
            val reminder = call(r, """{"action":"add","event_id":$event,"minutes":15}""")
            val reminderId = id(reminder, "reminder_id")
            assertEquals(15, list(r, event).single().jsonObject.getValue(Reminders.MINUTES).jsonPrimitive.int)
            // 外部修改后必须拒绝撤销添加，不能覆盖较新的提醒。
            resolver.update(Reminders.CONTENT_URI, ContentValues().apply { put(Reminders.MINUTES, 20) }, "_id=? AND event_id=?", arrayOf("$reminderId", "$event"))
            val reminderToken = remember(reminder)
            assertTrue("不应删除已变更的提醒", runCatching { call("system_undo", """{"undo_token":"$reminderToken"}""") }.isFailure)
            assertEquals(20, list(r, event).single().jsonObject.getValue(Reminders.MINUTES).jsonPrimitive.int)
            resolver.update(Reminders.CONTENT_URI, ContentValues().apply { put(Reminders.MINUTES, 15) }, "_id=? AND event_id=?", arrayOf("$reminderId", "$event"))
            call("system_undo", """{"undo_token":"$reminderToken"}""")
            assertTrue(list(r, event).isEmpty())
            val newReminder = call(r, """{"action":"add","event_id":$event,"minutes":15}""")
            remember(newReminder)
            val removedReminder = call(r, """{"action":"remove","event_id":$event,"reminder_id":${id(newReminder, "reminder_id")}}""")
            assertTrue(list(r, event).isEmpty())
            undo(removedReminder)
            assertEquals(1, list(r, event).size)

            val attendee = call(a, """{"action":"add","event_id":$event,"name":"测试参会人","email":"guest@example.test"}""")
            remember(attendee)
            val attendeeId = id(attendee, "attendee_id")
            assertTrue(list(a, event).any { it.jsonObject.getValue("id").jsonPrimitive.long == attendeeId })
            val removedAttendee = call(a, """{"action":"remove","event_id":$event,"attendee_id":$attendeeId}""")
            assertFalse(list(a, event).any { it.jsonObject.getValue("id").jsonPrimitive.long == attendeeId })
            undo(removedAttendee)
            assertTrue(list(a, event).any { it.jsonObject.getValue(Attendees.ATTENDEE_EMAIL).jsonPrimitive.contentOrNull == "guest@example.test" })

            val deleted = call("calendar_delete", """{"id":$event}""")
            val restored = id(undo(deleted), "id")
            assertNotEquals(event, restored)
            val uri = ContentUris.withAppendedId(Events.CONTENT_URI, restored)
            resolver.query(uri, arrayOf(Events.TITLE, Events.DTSTART, Events.DTEND, Events.CALENDAR_ID), null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals(title, it.getString(0))
                assertEquals(start, it.getLong(1))
                assertEquals(end, it.getLong(2))
                assertEquals(calendarId, it.getLong(3))
            }
            assertEquals(15, list(r, restored).single().jsonObject.getValue(Reminders.MINUTES).jsonPrimitive.int)
            assertTrue(list(a, restored).any { it.jsonObject.getValue(Attendees.ATTENDEE_EMAIL).jsonPrimitive.contentOrNull == "guest@example.test" })
        } finally {
            try {
                val uri = asSyncAdapter(ContentUris.withAppendedId(Calendars.CONTENT_URI, calendarId))
                assertEquals("只删除本次创建的临时日历", 1, resolver.delete(uri, null, null))
            } finally {
                prefs.edit().also { edit -> tokens.forEach { edit.remove("undo-$it").remove("undo-expected-$it") } }.commit()
            }
        }
    }

    @Test fun callLogFormatAndLimitWithoutLoggingPrivateData() = runBlocking {
        assumeTrue(BuildConfig.SIDELOAD && broker.granted("call_log"))
        val result = json(call("calllog_query", """{"limit":10000}"""))
        assertEquals(100, result.getValue("limit").jsonPrimitive.int)
        val rows = result.getValue("items").jsonArray
        assertTrue(rows.size <= 100)
        for (row in rows) {
            val obj = row.jsonObject
            assertTrue(obj.getValue("number").jsonPrimitive.isString && obj.getValue("cached_name").jsonPrimitive.isString)
            assertTrue(obj.getValue("type").jsonPrimitive.content in setOf("incoming", "outgoing", "missed", "rejected", "blocked", "voicemail", "unknown"))
            assertTrue(runCatching { Instant.parse(obj.getValue("date").jsonPrimitive.content) }.isSuccess)
            assertTrue(obj.getValue("duration_seconds").jsonPrimitive.longOrNull != null)
        }
    }

    @Test fun smsFormatAndLimitWithoutLoggingPrivateData() = runBlocking {
        assumeTrue(BuildConfig.SIDELOAD && broker.granted("sms"))
        for (box in listOf("inbox", "sent")) {
            val result = call("sms_query", """{"box":"$box","limit":10000}""")
            val rows = json(result.substringBeforeLast('\n')).also {
                assertEquals(box, it.getValue("box").jsonPrimitive.content)
                assertEquals(50, it.getValue("limit").jsonPrimitive.int)
            }.getValue("items").jsonArray
            assertTrue(rows.size <= 50)
            assertTrue(Regex("filtered_codes=[0-9]+").matches(result.substringAfterLast('\n')))
            for (row in rows) {
                val obj = row.jsonObject
                assertTrue(obj.getValue("address").jsonPrimitive.isString)
                assertTrue(obj.getValue("body").jsonPrimitive.content.length <= 500)
                assertTrue(runCatching { Instant.parse(obj.getValue("date").jsonPrimitive.content) }.isSuccess)
                assertTrue(obj.getValue("read").jsonPrimitive.booleanOrNull != null)
            }
        }
    }

    @Test fun hostAppliesExpectedApprovalLevels() {
        val host = EntryPointAccessors.fromApplication(app, VideoStudioEntryPoint::class.java).hostTools()
        fun level(name: String, args: String = "{}"): Int = host.decorate(tools.getValue(name)).approvalLevel!!.invoke(args)
        for (name in listOf("calendar_delete", "phone_dial", "sms_compose", "contacts_insert")) assertEquals(name, 1, level(name))
        for (name in listOf("calendar_reminder", "calendar_attendees")) {
            assertEquals(0, level(name, """{"action":"list"}"""))
            assertEquals(1, level(name, """{"action":"add"}"""))
            assertEquals(1, level(name, """{"action":"remove"}"""))
        }
        if (BuildConfig.SIDELOAD) {
            assertEquals(0, level("calllog_query"))
            assertEquals(0, level("sms_query"))
            assertEquals(0, level("sms_query", """{"include_codes":false}"""))
            assertEquals(2, level("sms_query", """{"include_codes":true}"""))
        }
    }

    private suspend fun call(name: String, args: String): String = tools.getValue(name).executor.execute(args).let {
        assertFalse("$name 执行失败", it.isError)
        it.content
    }

    private fun json(value: String): JsonObject = try {
        Json.parseToJsonElement(value).jsonObject
    } catch (_: IllegalArgumentException) {
        throw AssertionError("工具结果不是预期的 JSON 对象")
    }
}
