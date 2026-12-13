package dev.aiharness.ui

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.workspace.MeetingScheduleDraft
import dev.aiharness.feature.workspace.MeetingScheduleCalendarLaunchResult
import java.time.Instant
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class MeetingScheduleCalendarHandoffTest {
    private val review = MeetingScheduleDraft.Validated(
        title = "Synthetic event",
        startEpochMillis = Instant.parse("2030-11-03T05:30:00.123Z").toEpochMilli(),
        endEpochMillis = Instant.parse("2030-11-03T06:30:00.456Z").toEpochMilli(),
        zoneId = ZoneId.of("America/New_York"),
    )

    @Test fun `chooser carries only the MT7 intent and preserves exact milliseconds`() {
        val started = mutableListOf<Intent>()
        assertNull(launchMeetingScheduleCalendarChooser(review) { started += it })
        val chooser = started.single()
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertEquals(setOf(Intent.EXTRA_INTENT), assertNotNull(chooser.extras).keySet())
        assertNull(chooser.`package`)
        assertNull(chooser.component)
        assertNull(chooser.data)
        assertNull(chooser.clipData)
        assertEquals(0, chooser.flags)
        val insert = assertNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_INSERT, insert.action)
        assertEquals(Events.CONTENT_URI, insert.data)
        assertNull(insert.`package`)
        assertNull(insert.component)
        assertNull(insert.selector)
        assertNull(insert.clipData)
        assertEquals(0, insert.flags)
        assertEquals(setOf(Events.TITLE, CalendarContract.EXTRA_EVENT_BEGIN_TIME, CalendarContract.EXTRA_EVENT_END_TIME),
            assertNotNull(insert.extras).keySet())
        assertEquals(review.title, insert.getStringExtra(Events.TITLE))
        assertEquals(review.startEpochMillis, insert.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1))
        assertEquals(review.endEpochMillis, insert.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1))
    }

    @Test fun `unavailable activity and launch errors produce distinct local failures`() {
        assertEquals(MeetingScheduleCalendarLaunchResult.NO_HANDLER, launchMeetingScheduleCalendarChooser(review) {
            throw ActivityNotFoundException()
        })
        assertEquals(MeetingScheduleCalendarLaunchResult.FAILED, launchMeetingScheduleCalendarChooser(review) {
            throw SecurityException()
        })
    }

    @Test fun `binding detects pause and navigation round trips before a stale read can finish`() {
        val host = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val models = ViewModelStore()
        val navigator = ComposeNavigator()
        val nav = NavHostController(ApplicationProvider.getApplicationContext<Application>()).apply {
            setLifecycleOwner(host)
            setViewModelStore(models)
            navigatorProvider.addNavigator(navigator)
            graph = createGraph(startDestination = "meeting") { composable("meeting") {} }
        }
        host.lifecycle.currentState = Lifecycle.State.RESUMED
        val entry = assertNotNull(nav.currentBackStackEntry)
        navigator.onTransitionComplete(entry)
        val started = mutableListOf<Intent>()
        val binding = meetingScheduleCalendarHandoff(nav, entry, host.lifecycle) { started += it }
        var invalidations = 0
        val unregister = binding.observeInactive { invalidations++ }
        try {
            assertTrue(binding.isCurrentPage())
            host.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            assertFalse(binding.isCurrentPage())
            binding.launch(review)
            host.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            assertTrue(binding.isCurrentPage())
            assertTrue(invalidations > 0)
            val beforeNavigation = invalidations
            nav.navigate("meeting") // Same route, different entry.
            val other = assertNotNull(nav.currentBackStackEntry)
            navigator.onTransitionComplete(entry)
            navigator.onTransitionComplete(other)
            assertFalse(binding.isCurrentPage())
            binding.launch(review)
            assertTrue(nav.popBackStack())
            navigator.onTransitionComplete(other)
            navigator.onTransitionComplete(entry)
            assertTrue(binding.isCurrentPage())
            assertTrue(invalidations > beforeNavigation)
            assertTrue(started.isEmpty())
        } finally {
            unregister()
            host.lifecycle.currentState = Lifecycle.State.DESTROYED
            models.clear()
        }
    }
}
