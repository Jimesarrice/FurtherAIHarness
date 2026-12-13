package dev.aiharness.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.feature.workspace.R as WorkspaceR
import dev.aiharness.feature.chat.R as ChatR
import dev.aiharness.core.ui.R as CoreR
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatMeetingReviewControlTest {
    private val compose = createRobolectricComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() { RuntimeEnvironment.setFontScale(2f) }
    }).around(compose)

    @Test
    @Suppress("DEPRECATION")
    fun narrowLargeTextCanChooseDenyAndConsentThenReviewWithoutChangingChat() {
        val reader = FakeReviewReader()
        val fake = FakeReviewExtraction()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var nav: ChatReviewNavFixture
        lateinit var page: ChatMeetingReviewPage
        compose.runOnUiThread {
            nav = ChatReviewNavFixture()
            page = nav.bind(scope, reader, fake)
        }
        try {
            compose.setContent {
                AiHarnessTheme {
                    CompositionLocalProvider(LocalReducedMotion provides true) {
                        Column {
                            ChatMeetingReviewControl(page)
                            Text("Existing chat conversation")
                        }
                    }
                }
            }
            val open = compose.onNodeWithTag("chat-meeting-review-open")
            val dismiss = compose.onNodeWithTag("meeting-action-cancel")
            val confirm = compose.onNodeWithTag("meeting-action-confirm")
            val sheet = compose.onNodeWithTag("app-sheet")
            val source = reviewSnapshot(REVIEW_TRANSCRIPT).source
            val meeting = reader.rows.last().title
            node(R.string.chat_meeting_review_open).assertIsDisplayed()
            open.performClick()
            node(R.string.chat_meeting_review_pick).assertIsDisplayed()
            val bounds = sheet.getUnclippedBoundsInRoot()
            assertEquals(320.dp, bounds.right - bounds.left)
            compose.onNodeWithText(meeting).performScrollTo().assertIsDisplayed().performClick()
            node(WorkspaceR.string.meeting_actions_confirm_title).assertIsDisplayed()
            compose.onNodeWithText(meeting).performScrollTo().assertIsDisplayed()
            node(WorkspaceR.string.meeting_actions_provider, "Synthetic review provider").performScrollTo().assertIsDisplayed()
            node(WorkspaceR.string.meeting_actions_model, "fake-extraction-model").performScrollTo().assertIsDisplayed()
            node(WorkspaceR.string.meeting_actions_endpoint, "https://synthetic.invalid:8111").performScrollTo().assertIsDisplayed()
            node(WorkspaceR.string.meeting_actions_source, source.meetingId, source.transcriptSha256).performScrollTo().assertIsDisplayed()
            val disclosure = text(WorkspaceR.string.meeting_actions_disclosure)
            assertTrue(disclosure.contains("entire original transcript"))
            assertFalse(disclosure.contains(REVIEW_TRANSCRIPT))
            compose.onNodeWithText(disclosure).performScrollTo().assertIsDisplayed()
            confirm.performScrollTo().assertIsDisplayed()
            dismiss.performScrollTo().assertIsDisplayed().performClick()
            sheet.assertDoesNotExist()
            compose.runOnIdle { assertTrue(fake.requests.isEmpty()) }

            open.performClick()
            compose.onNodeWithText(meeting).performScrollTo().performClick()
            compose.runOnIdle { ShadowDialog.getLatestDialog().onBackPressed() }
            sheet.assertDoesNotExist()
            compose.runOnIdle { assertTrue(fake.requests.isEmpty()) }

            open.performClick()
            compose.onNodeWithText(meeting).performScrollTo().performClick()
            confirm.performScrollTo().performClick()
            node(ChatR.string.meeting_review_title).assertIsDisplayed()
            compose.onNodeWithText(REVIEW_PROPOSAL).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Plan").assertDoesNotExist()
            node(ChatR.string.meeting_review_show_quotes).performScrollTo().performClick()
            compose.onNodeWithText("Plan").performScrollTo().assertIsDisplayed()
            node(CoreR.string.common_close).assertIsDisplayed().performClick()
            sheet.assertDoesNotExist()
            compose.onNodeWithText(REVIEW_PROPOSAL).assertDoesNotExist()
            compose.onNodeWithText("Existing chat conversation").assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, fake.requests.size) }
        } finally {
            compose.runOnUiThread { nav.close() }
            scope.cancel()
        }
    }

    private fun node(id: Int, vararg args: Any) = compose.onNodeWithText(text(id, *args))
    private fun text(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Application>().getString(id, *args)
}
