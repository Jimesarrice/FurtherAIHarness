package dev.aiharness.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import dev.aiharness.core.ui.components.ConfirmationHapticEffect
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.feature.chat.ApprovalPrompt
import dev.aiharness.feature.chat.ChatActivity
import dev.aiharness.feature.chat.ChatRunEnd
import dev.aiharness.feature.chat.ChatTaskProgress
import dev.aiharness.feature.chat.DeepyPet
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatActivityFeedbackTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test
    fun `run starts and reply ends each tick once across activity updates`() {
        val ticks = mutableListOf<Int>()
        val idle = ChatActivity("Chat", running = false, awaitingApproval = false)
        val previousEnd = ChatRunEnd(ChatRunEnd.Outcome.COMPLETE, 1L)
        val historical = idle.copy(runCount = 1, lastRunEnd = previousEnd)
        val activity = MutableStateFlow(mapOf("chat" to historical))
        compose.setContent { RecordHaptics(ticks) { ChatActivityHaptics(activity) } }

        fun expectTicks(count: Int) = compose.runOnIdle { assertTicks(count, ticks) }
        fun publish(chat: ChatActivity) = compose.runOnIdle { activity.value = mapOf("chat" to chat) }

        expectTicks(0)
        val running = historical.copy(running = true, runCount = 2)
        publish(running)
        expectTicks(1)
        publish(running.copy(taskProgress = ChatTaskProgress(1, 2, "Drafting")))
        expectTicks(1)
        publish(running.copy(awaitingApproval = true))
        expectTicks(1)

        val completed = running.copy(running = false, lastRunEnd = ChatRunEnd(ChatRunEnd.Outcome.COMPLETE, 2L))
        publish(completed)
        expectTicks(2)
        publish(completed.copy(title = "Renamed"))
        expectTicks(2)

        val nextRun = completed.copy(running = true, runCount = 3)
        publish(nextRun)
        expectTicks(3)
        publish(nextRun.copy(running = false, lastRunEnd = ChatRunEnd(ChatRunEnd.Outcome.INCOMPLETE, 3L)))
        expectTicks(4)

        val silentOutcomes = listOf(ChatRunEnd.Outcome.ERROR, ChatRunEnd.Outcome.CANCELLED, ChatRunEnd.Outcome.NO_REPLY)
        silentOutcomes.forEachIndexed { index, outcome ->
            val start = activity.value.getValue("chat").copy(running = true, runCount = 4L + index)
            publish(start)
            expectTicks(5 + index)
            publish(start.copy(running = false, lastRunEnd = ChatRunEnd(outcome, 4L + index)))
            expectTicks(5 + index)
        }
    }

    @Test
    fun `visible approval ticks once per request across recompositions`() {
        val ticks = mutableListOf<Int>()
        var request by mutableStateOf<ApprovalPrompt?>(null)
        var revision by mutableStateOf(0)
        compose.setContent {
            RecordHaptics(ticks) {
                request?.let { ConfirmationHapticEffect(it) }
                Text("Revision $revision")
            }
        }
        compose.runOnIdle { assertTicks(0, ticks) }
        val first = ApprovalPrompt("synthetic", "fixture", "{}")
        compose.runOnIdle { request = first }
        compose.runOnIdle { assertTicks(1, ticks) }
        compose.runOnIdle { revision++ }
        compose.onNodeWithText("Revision 1").assertIsDisplayed()
        compose.runOnIdle { assertTicks(1, ticks) }
        compose.runOnIdle { request = ApprovalPrompt(first.callId, first.toolName, first.argumentsJson) }
        compose.runOnIdle { assertTicks(2, ticks) }
        compose.runOnIdle { request = null }
        compose.runOnIdle { assertTicks(2, ticks) }
    }

    @Test
    fun `Deepy prefers current activity and otherwise prioritizes approvals`() {
        val idle = ChatActivity("Current", running = false, awaitingApproval = false,
            lastRunEnd = ChatRunEnd(ChatRunEnd.Outcome.COMPLETE, 1L))
        val working = idle.copy(title = "Working", running = true, lastRunEnd = null)
        val approval = working.copy(title = "Approval", awaitingApproval = true)
        val active = mapOf("current" to idle, "working" to working, "approval" to approval)
        assertSame(working, deepyActivity(active, "working"))
        assertSame(approval, deepyActivity(active, "current"))
        assertSame(working, deepyActivity(active - "approval", "current"))
        val latest = idle.copy(title = "Latest", lastRunEnd = ChatRunEnd(ChatRunEnd.Outcome.ERROR, 2L))
        val finished = mapOf("current" to idle, "latest" to latest)
        assertSame(idle, deepyActivity(finished, "current"))
        assertSame(latest, deepyActivity(finished, null))
        assertNull(deepyActivity(emptyMap(), null))
    }

    @Test
    fun `Deepy toggles progress and exposes working waiting and error states`() {
        val idle = ChatActivity("Chat", running = false, awaitingApproval = false)
        var activity by mutableStateOf(idle)
        var concurrencyPending by mutableStateOf(false)
        compose.setContent { StatusPet(activity, concurrencyPending) }
        pet("Idle").assertIsDisplayed()
        compose.runOnIdle { concurrencyPending = true }
        pet("Waiting for confirmation").assertIsDisplayed()

        val running = idle.copy(running = true, taskProgress = ChatTaskProgress(1, 3, "Draft summary"))
        compose.runOnIdle {
            activity = running
            concurrencyPending = false
        }
        val working = pet("Model is working…").assertIsDisplayed()
        compose.onNodeWithText("Draft summary").assertDoesNotExist()
        assertEquals("Expand status bubble", working.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        working.performTouchInput { click() }
        compose.onNodeWithText("Draft summary").assertIsDisplayed()
        compose.onNodeWithText("1 of 3 tasks complete").assertIsDisplayed()
        assertEquals("Collapse status bubble", working.fetchSemanticsNode().config[SemanticsActions.OnClick].label)

        compose.runOnIdle {
            activity = running.copy(awaitingApproval = true, taskProgress = ChatTaskProgress(2, 3, "Review summary"))
        }
        val waiting = pet("Waiting for confirmation").assertIsDisplayed()
        compose.onNodeWithText("Draft summary").assertDoesNotExist()
        compose.onNodeWithText("Review summary").assertIsDisplayed()
        compose.onNodeWithText("2 of 3 tasks complete").assertIsDisplayed()
        waiting.performClick()
        compose.onNodeWithText("Review summary").assertDoesNotExist()
        compose.onNodeWithText("2 of 3 tasks complete").assertDoesNotExist()
        compose.runOnIdle { activity = idle.copy(lastRunEnd = ChatRunEnd(ChatRunEnd.Outcome.ERROR, System.nanoTime())) }
        pet("Something went wrong").assertIsDisplayed()
    }

    @Test
    fun `Deepy leaves the page background visible in both forms`() {
        val pageColor = Color(0xFF448866)
        val idle = ChatActivity("Chat", running = false, awaitingApproval = false)
        lateinit var rootView: View
        compose.setContent {
            rootView = LocalView.current
            Box(Modifier.background(pageColor).padding(12.dp)) { StatusPet(idle) }
        }

        val pet = pet("Idle")
        fun assertTransparentTopEdge() {
            val bounds = pet.fetchSemanticsNode().boundsInRoot
            compose.runOnIdle {
                val bitmap = Bitmap.createBitmap(rootView.width, rootView.height, Bitmap.Config.ARGB_8888)
                rootView.draw(Canvas(bitmap))
                val x = bounds.center.x.toInt()
                val top = bounds.top.toInt()
                assertEquals(pageColor.toArgb(), bitmap.getPixel(x, top - 1), "Page above Deepy")
                // At mdpi this falls inside the 2 dp top padding, centered away from rounded corners.
                assertEquals(pageColor.toArgb(), bitmap.getPixel(x, top + 1), "Page through Deepy")
            }
        }

        assertTransparentTopEdge()
        pet.performClick()
        compose.onNodeWithText("Idle").assertIsDisplayed()
        assertTransparentTopEdge()
    }

    @Test
    fun `Deepy shows a fresh completion and returns to idle at timeout`() {
        val idle = ChatActivity("Chat", running = false, awaitingApproval = false)
        var activity by mutableStateOf(idle)
        compose.setContent { StatusPet(activity) }
        pet("Idle").assertIsDisplayed()
        compose.runOnIdle { activity = idle.copy(lastRunEnd = ChatRunEnd(ChatRunEnd.Outcome.COMPLETE, System.nanoTime())) }
        pet("Reply complete").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(1_000)
        pet("Reply complete").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(8_000)
        pet("Idle").assertIsDisplayed()
        compose.runOnIdle {
            activity = idle.copy(lastRunEnd = ChatRunEnd(ChatRunEnd.Outcome.COMPLETE, System.nanoTime() - 10_000_000_000L))
        }
        pet("Idle").assertIsDisplayed()
    }

    private fun pet(status: String) = compose.onNodeWithContentDescription("Deepy: $status")

    private fun assertTicks(count: Int, ticks: List<Int>) {
        assertEquals(List(count) { HapticFeedbackConstants.CLOCK_TICK }, ticks)
    }

    @Composable
    private fun RecordHaptics(ticks: MutableList<Int>, content: @Composable () -> Unit) {
        val context = LocalContext.current
        val owner = LocalLifecycleOwner.current
        val view = remember(context, owner) {
            object : View(context) {
                override fun performHapticFeedback(feedbackConstant: Int): Boolean {
                    ticks += feedbackConstant
                    return true
                }
            }.apply { setViewTreeLifecycleOwner(owner) }
        }
        CompositionLocalProvider(LocalView provides view, content = content)
    }

    @Composable
    private fun StatusPet(activity: ChatActivity, concurrencyPending: Boolean = false) {
        var expanded by remember { mutableStateOf(false) }
        MaterialTheme {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                DeepyPet(
                    status = rememberDeepyStatus(activity, concurrencyPending),
                    expanded = expanded,
                    onToggle = { expanded = !expanded },
                    taskProgress = activity.taskProgress,
                )
            }
        }
    }
}
