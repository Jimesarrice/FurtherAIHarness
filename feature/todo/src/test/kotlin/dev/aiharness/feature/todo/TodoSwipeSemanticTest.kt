package dev.aiharness.feature.todo

import android.app.Application
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.todo.Todo
import dev.aiharness.core.data.todo.TodoDetails
import dev.aiharness.core.ui.theme.AiHarnessTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class TodoSwipeSemanticTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun openRowRevealsCompleteAndDelete() {
        revealActions()

        assertAction(R.string.todo_swipe_complete, R.string.todo_swipe_complete_label)
        assertAction(R.string.todo_swipe_delete, R.string.todo_swipe_delete_label)
        assertNoAction(R.string.todo_swipe_restore)
    }

    @Test
    fun openRowRevealsCompletePostponeAndDeleteAndTappingPostponeClosesActions() {
        var postponed = false
        revealActions(onPostpone = { postponed = true })

        assertAction(R.string.todo_swipe_complete, R.string.todo_swipe_complete_label)
        assertAction(R.string.todo_swipe_postpone, R.string.todo_swipe_postpone_label)
        assertAction(R.string.todo_swipe_delete, R.string.todo_swipe_delete_label)
        compose.onNode(hasContentDescription(string(R.string.todo_swipe_postpone))).performTouchInput { click() }

        compose.runOnIdle { org.junit.Assert.assertTrue(postponed) }
        assertNoAction(R.string.todo_swipe_postpone)
    }

    @Test
    fun completedRowRevealsOnlyDelete() {
        revealActions(completedAt = 1L)

        assertAction(R.string.todo_swipe_delete, R.string.todo_swipe_delete_label)
        assertNoAction(R.string.todo_swipe_complete)
        assertNoAction(R.string.todo_swipe_postpone)
        assertNoAction(R.string.todo_swipe_restore)
    }

    @Test
    fun trashRowRevealsOnlyRestore() {
        revealActions(inTrash = true)

        assertAction(R.string.todo_swipe_restore, R.string.todo_restore)
        assertNoAction(R.string.todo_swipe_complete)
        assertNoAction(R.string.todo_swipe_postpone)
        assertNoAction(R.string.todo_swipe_delete)
    }

    private fun revealActions(completedAt: Long? = null, inTrash: Boolean = false, onPostpone: () -> Unit = {}) {
        val todo = Todo("sample", TodoDetails(title = "Sample task"), 0L, 0L, completedAt, if (inTrash) 2L else null, 1L)
        val day = TodoDay.current()
        compose.setContent {
            AiHarnessTheme {
                TodoRow(
                    todo = todo,
                    inTrash = inTrash,
                    enabled = true,
                    day = day,
                    dates = rememberTodoDates(day.zone),
                    onEdit = {},
                    onComplete = {},
                    onDelete = {},
                    onPostpone = onPostpone,
                    onRestore = {},
                )
            }
        }
        compose.onNodeWithTag("todo-row-sample").performTouchInput {
            // Release below the 40% threshold, with no fling into the dismiss action.
            swipeLeft(startX = width * 0.8f, endX = width * 0.5f, durationMillis = 700)
        }
    }

    private fun assertAction(description: Int, label: Int) {
        compose.onNode(
            hasContentDescription(string(description)) and hasText(string(label)) and hasClickAction() and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button),
        ).assertIsDisplayed()
    }

    private fun assertNoAction(description: Int) {
        compose.onNode(hasContentDescription(string(description))).assertDoesNotExist()
    }

    private fun string(id: Int): String = ApplicationProvider.getApplicationContext<Application>().getString(id)
}
