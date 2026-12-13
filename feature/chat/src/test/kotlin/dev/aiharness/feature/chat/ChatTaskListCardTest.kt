package dev.aiharness.feature.chat

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.aiharness.core.session.TaskItemStatus
import dev.aiharness.core.session.TaskListDisplay
import dev.aiharness.core.session.TaskListItem
import dev.aiharness.core.session.TaskListSnapshot
import dev.aiharness.core.ui.theme.AiHarnessTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatTaskListCardTest {
    @get:Rule val compose = createComposeRule()

    @Test fun expandsLiteralTaskTextAndDistinguishesInterruptedFromLiveProgress() {
        val snapshot = TaskListSnapshot("fixture", 2, listOf(
            TaskListItem("item-1", "**Literal text**", TaskItemStatus.COMPLETED),
            TaskListItem("item-2", "Verify fixture", TaskItemStatus.IN_PROGRESS),
        ))
        val running = mutableStateOf(true)
        compose.setContent {
            AiHarnessTheme {
                ChatTaskListCard(TaskListDisplay(snapshot, if (running.value) null else "CANCELLED"), running.value)
            }
        }
        compose.onAllNodesWithText("Task list").assertCountEquals(1)
        compose.onNodeWithText("1 of 2 complete · In progress").assertIsDisplayed()
        compose.onNodeWithText("Current: Verify fixture").assertIsDisplayed()
        val completedItem = compose.onNodeWithText("Completed: **Literal text**")
        completedItem.assertDoesNotExist()
        compose.onNodeWithText("Expand").performClick()
        completedItem.assertIsDisplayed()
        compose.runOnIdle { running.value = false }
        compose.onNodeWithText("1 of 2 complete · Interrupted").assertIsDisplayed()
        compose.onNodeWithText("Last active: Verify fixture").assertIsDisplayed()
        completedItem.assertIsDisplayed()
        compose.onNodeWithText("Collapse").performClick()
        completedItem.assertDoesNotExist()
    }
}
