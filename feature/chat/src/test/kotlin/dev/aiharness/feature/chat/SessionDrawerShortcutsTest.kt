package dev.aiharness.feature.chat

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.theme.AiHarnessTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
class SessionDrawerShortcutsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun todoAndAutomationAreEqualButtonsAndMailStaysHidden() {
        val events = mutableListOf<String>()
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                    SessionDrawer(
                        sessions = emptyList(),
                        error = null,
                        selectedSessionId = null,
                        appName = "Further AI Harness",
                        versionName = "2.1",
                        onClose = { events += "close" },
                        onNewChat = {},
                        onOpenSession = {},
                        onOpenWorkspace = {},
                        onDeleteSession = { _, _ -> },
                        previewDeletion = { error("Unexpected deletion") },
                        onOpenTodo = { events += "todo" },
                        onOpenAutomation = { events += "automation" },
                    )
                }
            }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        val todo = compose.onNodeWithText(context.getString(CoreR.string.nav_todo)).assert(button)
        val automation = compose.onNodeWithText(context.getString(CoreR.string.automation_title)).assert(button)
        val a = todo.getUnclippedBoundsInRoot()
        val b = automation.getUnclippedBoundsInRoot()
        assertEquals(a.top, b.top)
        assertEquals(a.bottom, b.bottom)
        assertTrue(a.right <= b.left)
        val todoWidth = a.right - a.left
        val automationWidth = b.right - b.left
        assertTrue(kotlin.math.abs(todoWidth.value - automationWidth.value) <= 1f)
        assertTrue(todoWidth >= 48.dp && automationWidth >= 48.dp && a.bottom - a.top >= 48.dp)
        compose.onNodeWithText(context.getString(CoreR.string.mail_title)).assertDoesNotExist()
        todo.performClick()
        automation.performClick()
        compose.runOnIdle { assertEquals(listOf("close", "todo", "close", "automation"), events) }
    }
}
