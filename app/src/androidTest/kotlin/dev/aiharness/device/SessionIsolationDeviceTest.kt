package dev.aiharness.device

import android.app.Instrumentation
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.aiharness.MainActivity
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.repo.SessionRepository
import dev.aiharness.core.data.session.RoomEventStore
import dev.aiharness.core.session.SessionEvent
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the actual NavHost + Hilt SavedStateHandle rather than a fake navigation model. */
@RunWith(AndroidJUnit4::class)
class SessionIsolationDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test(timeout = 120_000)
    fun newChatAndHistorySwitchDoNotReusePreviousConversation() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val db = Room.databaseBuilder(context, AiHarnessDatabase::class.java, AiHarnessDatabase.NAME)
            .addMigrations(*AiHarnessDatabase.ALL_MIGRATIONS).build()
        val repo = SessionRepository(db.sessionDao())
        val events = RoomEventStore(db)
        var baseline: Set<String>? = null
        var launchAttempted = false
        try {
            val existingIds = withTimeout(15_000) { repo.observeAll().first().map { it.id }.toSet() }
            baseline = existingIds
            val stamp = System.nanoTime()
            val firstText = "AUDIT_FIRST_$stamp"
            val firstAnswer = "ANSWER_FIRST_$stamp"
            val latestText = "AUDIT_LATEST_$stamp"
            val secondText = "AUDIT_SECOND_$stamp"
            val (first, second) = withTimeout(15_000) {
                val first = repo.create("audit-A-$stamp")
                val second = repo.create("audit-B-$stamp")
                events.append(first.id, SessionEvent.UserMessage(firstText))
                val answer = events.append(first.id, SessionEvent.AssistantStep(firstAnswer))
                events.append(first.id, SessionEvent.CompactionSummary("Fixture summary", answer.seq))
                events.append(first.id, SessionEvent.UserMessage(latestText))
                events.append(second.id, SessionEvent.UserMessage(secondText))
                first to second
            }
            launchAttempted = true
            launchMainActivity(instrumentation)
            awaitResumedActivity()
            val menu = context.getString(dev.aiharness.core.ui.R.string.common_menu)
            val back = context.getString(dev.aiharness.core.ui.R.string.common_back)
            fun hasNode(description: String) =
                compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
            // Since d0eabb0 only drawer pages (sessions, workspace) show the menu button; chat pages show a back arrow.
            fun waitForNavButton() {
                compose.waitUntil(15_000) { hasNode(menu) || hasNode(back) }
            }
            fun isTextShown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            // The chat list auto-follows to the bottom, so on a short landscape screen the message can be
            // scrolled out and not composed. Scroll each lazy list toward it before checking.
            fun waitFor(text: String) {
                compose.waitUntil(15_000) {
                    if (!isTextShown(text)) {
                        val count = compose.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().size
                        for (i in 0 until count) {
                            runCatching {
                                compose.onAllNodes(hasScrollToIndexAction())[i].performScrollToNode(hasText(text))
                            }
                        }
                    }
                    isTextShown(text)
                }
            }
            fun openDrawer() {
                if (!hasNode(menu)) {
                    // Chat back stack is sessions -> chat, so back lands on the page that owns the menu button.
                    compose.onNodeWithContentDescription(back).performClick()
                    compose.waitUntil(15_000) { hasNode(menu) }
                }
                compose.onNodeWithContentDescription(menu).performClick()
            }
            waitForNavButton()
            repeat(3) {
                openDrawer()
                compose.onNodeWithText(first.title).performClick()
                waitFor(latestText)
                waitFor(firstText)
                waitFor(firstAnswer)
                compose.onNodeWithText(secondText).assertDoesNotExist()
                openDrawer()
                compose.onNodeWithText(second.title).performClick()
                waitFor(secondText)
                compose.onNodeWithText(firstText).assertDoesNotExist()
                compose.onNodeWithText(latestText).assertDoesNotExist()
            }
            openDrawer()
            compose.onNodeWithText(context.getString(dev.aiharness.feature.chat.R.string.drawer_new_chat)).performClick()
            compose.waitForIdle()
            compose.onNodeWithText(firstText).assertDoesNotExist()
            compose.onNodeWithText(secondText).assertDoesNotExist()
            val fresh = withTimeout(15_000) {
                repo.observeAll().first().single { it.id !in existingIds && it.id != first.id && it.id != second.id }
            }
            // Draft provenance bookkeeping (DraftSources) is not conversation content; only messages count here.
            assertEquals(
                emptyList<Any>(),
                withTimeout(15_000) { events.events(fresh.id) }.filter { it.event !is SessionEvent.DraftSources },
            )
            val activity = onMainThread {
                checkNotNull(resumedMainActivity()) { "No resumed MainActivity to recreate" }.apply { recreate() }
            }
            awaitResumedActivity(previous = activity)
            waitForNavButton()
            compose.onNodeWithText(secondText).assertDoesNotExist()
            openDrawer()
            compose.onNodeWithText(first.title).performClick()
            waitFor(firstText)
            compose.onNodeWithText(firstText).assertExists()
            assertEquals(firstText, (withTimeout(15_000) { events.events(first.id) }.first().event as SessionEvent.UserMessage).content)
        } finally {
            try {
                if (launchAttempted) {
                    onMainThread {
                        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                        Stage.values().filter { it != Stage.DESTROYED }
                            .flatMap { monitor.getActivitiesInStage(it) }
                            .filterIsInstance<MainActivity>()
                            .forEach { it.finish() }
                    }
                }
            } finally {
                try {
                    baseline?.let { existingIds ->
                        withContext(NonCancellable) {
                            withTimeout(15_000) {
                                repo.observeAll().first().filter { it.id !in existingIds }.forEach { repo.delete(it.id) }
                            }
                        }
                    }
                } finally {
                    db.close()
                }
            }
        }
    }

    private fun launchMainActivity(instrumentation: Instrumentation) {
        val component = "${instrumentation.targetContext.packageName}/${MainActivity::class.java.name}"
        // HyperOS can deny launches from the app UID. Read am's report from the shell UID.
        val launch = FutureTask {
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("am start -W -f 0x10008000 -n $component"),
            ).bufferedReader().use { it.readText() }
        }
        thread(isDaemon = true, name = "session-isolation-shell-launch") { launch.run() }
        val output = try {
            launch.get(30, SECONDS)
        } catch (e: TimeoutException) {
            throw AssertionError("Timed out waiting for am start -W to launch $component", e)
        } finally {
            launch.cancel(true)
        }
        assertTrue(
            "am start -W failed to launch $component:\n$output",
            !output.contains("Error", ignoreCase = true) && output.lineSequence().any { it.trim() == "Status: ok" },
        )
    }

    private fun awaitResumedActivity(previous: MainActivity? = null) {
        compose.waitUntil(15_000) {
            onMainThread { resumedMainActivity()?.let { it !== previous } ?: false }
        }
    }

    private fun resumedMainActivity(): MainActivity? =
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<MainActivity>().singleOrNull { !it.isFinishing }

    private fun <T> onMainThread(action: () -> T): T {
        val task = FutureTask { action() }
        check(Handler(Looper.getMainLooper()).post(task)) { "Could not post to the main thread" }
        return try {
            task.get(5, SECONDS)
        } catch (e: TimeoutException) {
            throw AssertionError("Timed out waiting for the main thread", e)
        } finally {
            task.cancel(false)
        }
    }
}
