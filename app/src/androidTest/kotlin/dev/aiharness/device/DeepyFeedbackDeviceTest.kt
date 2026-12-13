package dev.aiharness.device

import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.AppDialog
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.feature.chat.ChatActivity
import dev.aiharness.feature.chat.ChatRunEnd
import dev.aiharness.feature.chat.ChatTaskProgress
import dev.aiharness.feature.chat.DeepyPet
import dev.aiharness.ui.ChatActivityHaptics
import dev.aiharness.ui.rememberDeepyStatus
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeepyFeedbackDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val idle = ChatActivity(title = "Synthetic Deepy check", running = false, awaitingApproval = false)
    private val activity = MutableStateFlow(mapOf(SESSION to idle))
    private var confirmation by mutableStateOf(false)
    private var promptText by mutableStateOf("Synthetic confirmation")

    @Test fun petShowsWorkingProgressWaitingCompletionAndReturnsToIdle() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            mount(scenario, haptics = false)
            pet(R.string.chat_pet_idle).assertIsDisplayed()
            compose.onNodeWithTag(PET).performClick()
            val working = idle.copy(running = true, runCount = 1, taskProgress = ChatTaskProgress(1, 3, "Synthetic task"))
            compose.runOnIdle { activity.value = mapOf(SESSION to working) }
            pet(R.string.chat_pet_working).assertIsDisplayed()
            compose.onNodeWithText("Synthetic task").assertIsDisplayed()
            compose.onNodeWithText(text(R.string.chat_pet_task_progress, 1, 3)).assertIsDisplayed()
            compose.runOnIdle { activity.value = mapOf(SESSION to working.copy(awaitingApproval = true)) }
            pet(R.string.chat_pet_waiting).assertIsDisplayed()
            compose.runOnIdle {
                activity.value = mapOf(SESSION to idle.copy(runCount = 1, lastRunEnd = ended(ChatRunEnd.Outcome.COMPLETE)))
            }
            pet(R.string.chat_pet_complete).assertIsDisplayed()
            compose.waitUntil(12_000) {
                compose.onAllNodesWithContentDescription(description(R.string.chat_pet_idle)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag(PET).performClick()
            compose.onNodeWithText(text(R.string.chat_pet_idle)).assertDoesNotExist()
            pet(R.string.chat_pet_idle).assertIsDisplayed()
        }
    }

    @Test fun systemRecordsOneTickForStartApprovalAndReplyButNoneForCancellation() {
        assumeTrue("Enable Android system touch feedback to verify the vibrator", shell("settings get system haptic_feedback_enabled").trim() == "1")
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            mount(scenario, haptics = true)
            val baseline = deviceTicks()
            val working = idle.copy(running = true, runCount = 1)
            compose.runOnIdle { activity.value = mapOf(SESSION to working) }
            awaitTicks(baseline, 1)
            compose.runOnIdle { confirmation = true }
            compose.onNodeWithText("Synthetic confirmation").assertIsDisplayed()
            awaitTicks(baseline, 2)
            compose.runOnIdle { promptText = "Synthetic confirmation updated" }
            compose.onNodeWithText("Synthetic confirmation updated").assertIsDisplayed()
            assertEquals(2, (deviceTicks() - baseline).size)
            compose.runOnIdle {
                confirmation = false
                activity.value = mapOf(SESSION to idle.copy(runCount = 1, lastRunEnd = ended(ChatRunEnd.Outcome.COMPLETE)))
            }
            awaitTicks(baseline, 3)
            compose.runOnIdle { activity.value = mapOf(SESSION to working.copy(runCount = 2)) }
            awaitTicks(baseline, 4)
            compose.runOnIdle {
                activity.value = mapOf(SESSION to idle.copy(runCount = 2, lastRunEnd = ended(ChatRunEnd.Outcome.CANCELLED)))
            }
            compose.waitForIdle()
            assertEquals(4, (deviceTicks() - baseline).size)
        }
    }

    private fun mount(scenario: ActivityScenario<ComponentActivity>, haptics: Boolean) {
        scenario.onActivity { host ->
            host.setContent {
                AiHarnessTheme {
                    if (haptics) ChatActivityHaptics(activity)
                    val sessions by activity.collectAsStateWithLifecycle()
                    val chat = sessions.getValue(SESSION)
                    var expanded by remember { mutableStateOf(false) }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        DeepyPet(rememberDeepyStatus(chat, confirmation), expanded, { expanded = !expanded },
                            modifier = Modifier.testTag(PET), taskProgress = chat.taskProgress)
                    }
                    if (confirmation) AppDialog(promptText, confirm = { confirmation = false }, dismiss = { confirmation = false })
                }
            }
        }
        compose.onNodeWithTag(PET).assertIsDisplayed()
    }

    private fun pet(label: Int) = compose.onNodeWithContentDescription(description(label))

    private fun description(label: Int) = text(R.string.chat_pet_description, text(label))

    private fun text(id: Int, vararg args: Any): String = instrument.targetContext.getString(id, *args)

    private fun ended(outcome: ChatRunEnd.Outcome) = ChatRunEnd(outcome, System.nanoTime())

    private fun awaitTicks(before: Set<String>, count: Int) {
        compose.waitUntil(5_000) { (deviceTicks() - before).size >= count }
        assertEquals(count, (deviceTicks() - before).size)
    }

    private fun deviceTicks(): Set<String> {
        val owner = "${instrument.targetContext.packageName} (uid="
        return shell("dumpsys vibrator_manager").lineSequence()
            .filter { owner in it && "performHapticFeedback(constant=4)" in it }
            .map { it.substringBefore('|').trim() }
            .toSet()
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrument.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private companion object {
        const val SESSION = "deepy-fixture"
        const val PET = "deepy-device-pet"
    }
}
