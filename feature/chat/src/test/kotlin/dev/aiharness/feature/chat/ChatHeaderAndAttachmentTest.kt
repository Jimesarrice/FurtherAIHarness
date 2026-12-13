package dev.aiharness.feature.chat

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.session.SessionStatistics
import dev.aiharness.core.ui.components.LargeTitleTopBar
import dev.aiharness.core.ui.theme.AiHarnessTheme
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatHeaderAndAttachmentTest {
    @get:Rule val compose = createComposeRule()

    @Test fun compactTokenCountUsesReadableUnits() {
        assertEquals("999", compactTokenCount(999, Locale.US))
        assertEquals("12.3k", compactTokenCount(12_345, Locale.US))
        assertEquals("1.2M", compactTokenCount(1_200_000, Locale.US))
        assertEquals("12,3k", compactTokenCount(12_345, Locale.FRANCE))
    }

    @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
    @Test fun narrowHeaderSeparatesTokenDetailsAndKeepsThemReadableAndDismissible() {
        val title = "Long conversation title ".repeat(12)
        val app = ApplicationProvider.getApplicationContext<Application>()
        compose.setContent {
            AiHarnessTheme {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.width(270.dp)) {
                        LargeTitleTopBar(
                            title = title,
                            largeTitle = false,
                            navigationIcon = { IconButton(onClick = {}) { Text("Back") } },
                            actions = {
                                SessionStatisticsAction(SessionStatistics(inputTokens = 12_345, measuredRequests = 1, requests = 1))
                                IconButton(onClick = {}) { Text("More") }
                            },
                        )
                    }
                }
            }
        }
        val stats = compose.onNodeWithTag("chat-token-statistics")
        val details = compose.onNodeWithTag("chat-token-details")
        val back = compose.onNodeWithText("Back").assertIsDisplayed().getUnclippedBoundsInRoot()
        val more = compose.onNodeWithText("More").assertIsDisplayed().getUnclippedBoundsInRoot()
        val usage = stats.assertIsDisplayed()
            .assert(hasContentDescription(app.getString(R.string.s7_chat_stats_button, "12.3k")))
            .getUnclippedBoundsInRoot()
        val actionDivider = compose.onNodeWithTag("chat-token-action-divider")
            .assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(1.dp, actionDivider.right - actionDivider.left)
        assertTrue(back.right <= usage.left && usage.right <= actionDivider.left && actionDivider.right <= more.left)
        details.assertDoesNotExist()
        stats.performClick()
        details.assertIsDisplayed()

        val sections = listOf(
            "Conversation statistics", "0 turns", "Tokens: 12,345", "Avg. first token",
            "Context: awaiting first request", "Input 12345", "reported usage",
        ).map { text ->
            compose.onNodeWithText(text, substring = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        }
        compose.onNodeWithText("Conversation statistics")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val panel = details.getUnclippedBoundsInRoot()
        val panelWidth = panel.right - panel.left
        assertTrue(panelWidth <= 320.dp)
        val dividers = compose.onAllNodesWithTag("chat-token-details-divider").assertCountEquals(sections.size - 1)
        sections.zipWithNext().forEachIndexed { index, (above, below) ->
            val divider = dividers[index].assertIsDisplayed().getUnclippedBoundsInRoot()
            assertEquals(1.dp, divider.bottom - divider.top)
            assertTrue(divider.right - divider.left >= panelWidth - 32.dp)
            assertTrue(above.bottom < divider.top && divider.bottom < below.top)
        }

        details.performSemanticsAction(SemanticsActions.Dismiss)
        details.assertDoesNotExist()
        stats.performClick()
        details.assertIsDisplayed().performTouchInput { click() }
        details.assertDoesNotExist()
    }

    @Test fun plusMenuShowsFourChoicesAndEachDispatchesOnlyItsOwnAction() {
        val selected = mutableListOf<Int>()
        compose.setContent {
            AiHarnessTheme {
                ChatAttachmentMenu(onFile = { selected += 0 }, onImage = { selected += 1 },
                    onPhoto = { selected += 2 }, onScan = { selected += 3 })
            }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val labels = listOf(R.string.s7_chat_file, R.string.s7_chat_image, R.string.s7_chat_photo, R.string.s7_chat_scan)
        val toggle = compose.onNodeWithTag("chat-attachment-menu")
        labels.forEachIndexed { index, resource ->
            val choice = compose.onNodeWithText(app.getString(resource))
            choice.assertDoesNotExist()
            toggle.performClick()
            labels.forEach { compose.onNodeWithText(app.getString(it)).assertIsDisplayed() }
            choice.performClick()
            choice.assertDoesNotExist()
            compose.runOnIdle { assertEquals((0..index).toList(), selected) }
        }
    }
}
