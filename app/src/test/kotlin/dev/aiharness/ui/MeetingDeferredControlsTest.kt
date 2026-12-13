package dev.aiharness.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.device.MeetingDeferredTickets.ArmResult
import dev.aiharness.device.MeetingDeferredTickets.Reconciliation
import dev.aiharness.device.MeetingRecordingForeground
import java.util.UUID
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.cancel
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingDeferredControlsTest {
    private val compose = createRobolectricComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() { RuntimeEnvironment.setFontScale(2f) }
    }).around(compose)

    @Test fun `wide labels and both sheet actions are reachable at 320dp with 2x font`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val application = ApplicationProvider.getApplicationContext<Application>()
        val service = MeetingRecordingForeground()
        fun nextCapture() = MeetingRecordingForeground.Command(service, Job(), "current-chat", true)
        val capture = MutableStateFlow<MeetingRecordingForeground.Command?>(nextCapture())
        lateinit var nav: ChatReviewNavFixture
        lateinit var route: ChatMeetingDeferredRoute
        lateinit var detach: () -> Unit
        var count by mutableStateOf<Int?>(null)
        var registrations = 0
        var cancellations = 0
        var ordinaryStops = 0
        compose.runOnUiThread {
            nav = ChatReviewNavFixture()
            route = ChatMeetingDeferredRoute(nav.nav, requireNotNull(nav.nav.currentBackStackEntry), nav.host.lifecycle,
                scope, capture) { id, pageScope, isForeground ->
                ChatMeetingDeferredPage(id, pageScope, isForeground, { capture.value }, stop = {
                    capture.value = null
                    ChatMeetingDeferredPage.Offer(2, { true }) { gate ->
                        check(gate.publish { registrations++; count = 2; true })
                        ArmResult.Armed(UUID(1, 2))
                    }
                }, reconcile = { Reconciliation.NothingToRetire })
            }
            detach = route.attach()
        }
        val page = route.page
        try {
            compose.setContent {
                AiHarnessTheme {
                    CompositionLocalProvider(LocalReducedMotion provides true) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            val owner by capture.collectAsState()
                            TextButton(onClick = { ordinaryStops++; capture.value = null }) { Text("Ordinary Stop") }
                            MeetingDeferredControls(page, owner, count) {
                                page.cancel({ count == 2 }) { cancellations++; count = null; true }
                            }
                        }
                    }
                }
            }
            val prepare = compose.onNodeWithTag("meeting-deferred-prepare")
            val confirm = compose.onNodeWithTag("meeting-deferred-confirm")
            val dismiss = compose.onNodeWithTag("meeting-deferred-dismiss")
            val sheet = compose.onNodeWithTag("app-sheet")
            compose.onNodeWithText("Ordinary Stop").assertIsDisplayed().performClick()
            sheet.assertDoesNotExist()
            compose.runOnIdle { assertEquals(1, ordinaryStops); capture.value = nextCapture() }
            prepare.assertIsDisplayed().performClick()
            assertEquals(320.dp, with(sheet.getUnclippedBoundsInRoot()) { right - left })
            val disclosure = application.resources.getQuantityString(R.plurals.meeting_deferred_tail_scope, 2, 2)
            compose.onNodeWithText(disclosure).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(application.getString(R.string.meeting_deferred_condition)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(application.getString(R.string.meeting_deferred_limits)).performScrollTo().assertIsDisplayed()
            confirm.performScrollTo().assertIsDisplayed()
            dismiss.performScrollTo().assertIsDisplayed().performClick()
            sheet.assertDoesNotExist()
            compose.runOnIdle { assertEquals(0, registrations); capture.value = nextCapture() }

            prepare.performClick()
            compose.runOnIdle {
                val old = checkNotNull(page.prepared)
                nav.host.lifecycle.currentState = Lifecycle.State.STARTED
                nav.host.lifecycle.currentState = Lifecycle.State.RESUMED
                page.confirm(old)
                assertEquals(0, registrations)
                capture.value = nextCapture()
            }
            sheet.assertDoesNotExist()
            prepare.performClick()
            compose.runOnIdle {
                val old = checkNotNull(page.prepared)
                nav.navigate("current-chat") // Same session ID, different entry.
                page.confirm(old)
                nav.pop()
                page.confirm(old)
                assertEquals(0, registrations)
                capture.value = nextCapture()
            }
            sheet.assertDoesNotExist()
            prepare.performClick()
            confirm.performScrollTo().assertIsDisplayed().performClick()
            sheet.assertDoesNotExist()
            compose.onNodeWithText(application.resources.getQuantityString(R.plurals.meeting_deferred_registered_scope, 2, 2))
                .performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("meeting-deferred-cancel-task").performScrollTo().assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(1, registrations); assertEquals(1, cancellations) }
        } finally {
            compose.runOnUiThread { detach(); nav.close() }
            scope.cancel()
        }
    }
}
