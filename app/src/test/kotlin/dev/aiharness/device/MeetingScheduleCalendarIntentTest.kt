package dev.aiharness.device

import android.app.Application
import android.content.Intent
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import dev.aiharness.core.workspace.MeetingScheduleDraft
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class MeetingScheduleCalendarIntentTest {
    private val overnight = MeetingScheduleDraft.Validated(
        title = "合成日程：跨日",
        startEpochMillis = millisAtOffset("2030-06-01T23:45:00.123+08:00"),
        endEpochMillis = millisAtOffset("2030-06-02T00:15:00.456+08:00"),
        zoneId = ZoneId.of("Asia/Shanghai"),
    )

    @Test
    fun `insert intent has only the reviewed title and standard time extras`() {
        val intent = buildMeetingScheduleCalendarIntent(overnight)

        assertEquals(Intent.ACTION_INSERT, intent.action)
        assertEquals(Events.CONTENT_URI, intent.data)
        assertNull(intent.type)
        assertNull(intent.component)
        assertNull(intent.`package`)
        assertNull(intent.selector)
        assertNull(intent.categories)
        assertNull(intent.clipData)
        assertEquals(0, intent.flags)
        assertEquals(
            setOf(Events.TITLE, CalendarContract.EXTRA_EVENT_BEGIN_TIME, CalendarContract.EXTRA_EVENT_END_TIME),
            assertNotNull(intent.extras).keySet(),
        )
        assertEquals(overnight.title, intent.getStringExtra(Events.TITLE))
    }

    @Test
    fun `crossing local midnight preserves both epoch milliseconds`() {
        val intent = buildMeetingScheduleCalendarIntent(overnight)

        assertTimes(intent, "2030-06-01T15:45:00.123Z", "2030-06-01T16:15:00.456Z")
    }

    @Test
    fun `both chosen offsets in a DST overlap survive the intent handoff`() {
        // 01:30 occurs twice in New York; the review has already selected each occurrence.
        val review = MeetingScheduleDraft.Validated(
            title = "合成日程：夏令时重叠",
            startEpochMillis = millisAtOffset("2030-11-03T01:30:00.789-04:00"),
            endEpochMillis = millisAtOffset("2030-11-03T01:30:00.789-05:00"),
            zoneId = ZoneId.of("America/New_York"),
        )

        assertTimes(buildMeetingScheduleCalendarIntent(review), "2030-11-03T05:30:00.789Z", "2030-11-03T06:30:00.789Z")
    }

    @Test
    fun `blank title is rejected`() {
        assertFailsWith<IllegalArgumentException> {
            buildMeetingScheduleCalendarIntent(overnight.copy(title = " \t"))
        }
    }

    @Test
    fun `end equal to or before start is rejected`() {
        for (end in listOf(overnight.startEpochMillis, overnight.startEpochMillis - 1)) {
            assertFailsWith<IllegalArgumentException> {
                buildMeetingScheduleCalendarIntent(overnight.copy(endEpochMillis = end))
            }
        }
    }

    private fun assertTimes(intent: Intent, start: String, end: String) {
        assertEquals(Instant.parse(start).toEpochMilli(), intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, Long.MIN_VALUE))
        assertEquals(Instant.parse(end).toEpochMilli(), intent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, Long.MIN_VALUE))
    }

    private fun millisAtOffset(value: String): Long = OffsetDateTime.parse(value).toInstant().toEpochMilli()
}
