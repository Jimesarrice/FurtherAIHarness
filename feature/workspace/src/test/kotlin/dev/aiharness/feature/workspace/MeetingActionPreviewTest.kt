package dev.aiharness.feature.workspace

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.workspace.MeetingActionCandidate
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingActionEvidence
import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingActionPreviewTest {
    @get:Rule val compose = createComposeRule()
    private val meeting = MeetingView("synthetic-meeting", "Synthetic meeting", "Plan on Friday.\nMeet next Monday.", "Old synthetic minutes")
    private val snapshot = MeetingTranscriptSnapshot.capture(meeting)
    private val target = MeetingActionTarget("Synthetic provider", "synthetic-model", "https://endpoint.invalid:8443")

    @Test fun `narrow large font consent scrolls to complete target disclosure confirm and cancel`() {
        var confirms = 0
        var cancels = 0
        val shown = MeetingActionConfirmationIdentity()
        var state by mutableStateOf(MeetingActionPreviewState(MeetingActionPhase.CONFIRM, target, snapshot,
            confirmationIdentity = shown))
        show {
            MeetingActionConfirmation(state, { assertSame(shown, it); confirms++ }, {
                assertSame(shown, it); cancels++; state = MeetingActionPreviewState(MeetingActionPhase.CANCELLED)
            })
        }
        compose.onNodeWithText(text(R.string.meeting_actions_provider, target.providerName)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.meeting_actions_model, target.modelId)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.meeting_actions_endpoint, target.endpointHost)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.meeting_actions_source, snapshot.source.meetingId, snapshot.source.transcriptSha256))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.meeting_actions_disclosure)).performScrollTo().assertIsDisplayed()
        node(R.string.meeting_actions_confirm).performScrollTo().assertIsDisplayed().assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(1, confirms); assertEquals(0, cancels) }
        node(CoreR.string.common_cancel).performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("meeting-action-consent").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, cancels) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `real detail click and dismissal forward the identity of the displayed request`() = runTest {
        var calls = 0
        var current = MeetingActionPreviewState()
        val controller = MeetingActionPreviewController(meeting.id, { snapshot }, object : MeetingActionExtractor {
            override suspend fun prepare() = object : PreparedMeetingActionExtraction {
                override val target = this@MeetingActionPreviewTest.target
                override suspend fun extract(snapshot: MeetingTranscriptSnapshot): MeetingActionCandidates {
                    calls++
                    return MeetingActionCandidates(snapshot.source, emptyList())
                }
            }
        }, backgroundScope, manual = null) { current = it }
        controller.prepare(); runCurrent()
        val first = current
        val old = assertNotNull(first.confirmationIdentity)
        var displayed by mutableStateOf(first)
        val confirms = mutableListOf<MeetingActionConfirmationIdentity>()
        val dismissals = mutableListOf<MeetingActionConfirmationIdentity>()
        show {
            MeetingDetailContent(meeting.id, MeetingDetailUiState(meeting = meeting, actions = displayed), {}, {},
                onConfirmActions = { confirms += it; controller.confirm(it) },
                onDismissActionConfirmation = { dismissals += it; controller.dismissConfirmation(it) })
        }
        val lateDismiss = assertNotNull(compose.onNodeWithTag("app-sheet").fetchSemanticsNode()
            .config[SemanticsActions.Dismiss].action)
        controller.dismissConfirmation(old)
        controller.prepare(); runCurrent()
        val replacement = current
        val fresh = assertNotNull(replacement.confirmationIdentity)
        assertNotSame(old, fresh)
        assertEquals(first.target, replacement.target)
        assertEquals(first.snapshot?.source, replacement.snapshot?.source)

        compose.onNodeWithTag("meeting-action-confirm").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertSame(old, confirms.single())
            assertSame(replacement, current)
            displayed = replacement // CONFIRM to CONFIRM without rendering an intermediate phase.
        }
        compose.onNodeWithTag("meeting-action-consent").assertIsDisplayed()
        compose.runOnIdle {
            lateDismiss()
            assertSame(old, dismissals.single())
            assertSame(replacement, current)
            assertEquals(0, calls)
        }
        compose.onNodeWithTag("meeting-action-confirm").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(2, confirms.size)
            assertSame(fresh, confirms.last())
            assertEquals(MeetingActionPhase.RUNNING, current.phase)
        }
        runCurrent()
        assertEquals(1, calls)
        assertEquals(MeetingActionPhase.PREVIEW, current.phase)
    }

    @Test fun `candidate preview exposes types missing owner literal time uncertainties and expandable evidence without writes`() {
        val todo = MeetingActionCandidate(MeetingActionKind.TODO, "Synthetic task", null, "Friday", listOf("Owner missing"),
            listOf(MeetingActionEvidence(0, 4, "Plan")))
        val event = MeetingActionCandidate(MeetingActionKind.SCHEDULE, "Synthetic event", "Team", "next Monday", emptyList(),
            listOf(MeetingActionEvidence(16, 33, "Meet next Monday.")))
        val result = MeetingActionCandidates(snapshot.source, listOf(todo, event))
        var state by mutableStateOf(MeetingDetailUiState(meeting = meeting, summary = meeting.summary,
            actions = MeetingActionPreviewState(MeetingActionPhase.PREVIEW, target, snapshot, result)))
        val actions = mutableListOf<String>()
        show {
            MeetingDetailContent(meeting.id, state, { actions += "minutes" }, { actions += "speak" },
                onPrepareActions = { actions += "prepare" })
        }
        val body = compose.onNode(hasScrollAction())
        body.performScrollToNode(hasText(text(R.string.meeting_actions_extract)))
        node(R.string.meeting_actions_extract).assertIsDisplayed().assertHasClickAction()
        body.performScrollToNode(hasText("Synthetic task"))
        compose.onNodeWithText("Synthetic task").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        body.performScrollToNode(hasText(text(R.string.meeting_actions_assignee, text(R.string.meeting_actions_missing))))
        compose.onNodeWithText(text(R.string.meeting_actions_assignee, text(R.string.meeting_actions_missing))).assertIsDisplayed()
        body.performScrollToNode(hasText(text(R.string.meeting_actions_time, "Friday")))
        compose.onNodeWithText(text(R.string.meeting_actions_time, "Friday")).assertIsDisplayed()
        body.performScrollToNode(hasText(text(R.string.meeting_actions_uncertainties, "Owner missing")))
        compose.onNodeWithText(text(R.string.meeting_actions_uncertainties, "Owner missing")).assertIsDisplayed()
        compose.onAllNodesWithText(text(R.string.meeting_actions_evidence))[0].performScrollTo().performClick()
        body.performScrollToNode(hasText("Plan"))
        compose.onNodeWithText("Plan").assertIsDisplayed()
        body.performScrollToNode(hasText(text(R.string.meeting_actions_schedule)))
        node(R.string.meeting_actions_schedule).assertIsDisplayed()
        body.performScrollToNode(hasText(text(R.string.meeting_actions_time, "next Monday")))
        compose.onNodeWithText(text(R.string.meeting_actions_time, "next Monday")).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(emptyList(), actions)
            state = state.copy(meeting = meeting.copy(transcript = "Changed source"))
        }
        body.performScrollToNode(hasText(text(R.string.meeting_actions_source_changed)))
        node(R.string.meeting_actions_source_changed).assertIsDisplayed()
        compose.onNodeWithText("Synthetic task").assertDoesNotExist()
        compose.onNodeWithText("Synthetic event").assertDoesNotExist()
    }

    @Test fun `meeting review entry is disabled until extraction is available`() {
        var canExtract by mutableStateOf(false)
        show { MeetingActionsSection(MeetingActionPreviewState(), meeting, {}, {}, canExtract = canExtract) }
        node(R.string.meeting_actions_extract).assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { canExtract = true }
        node(R.string.meeting_actions_extract).assertIsEnabled()
    }

    @Test fun `extract entry and empty loading failed cancelled states stay read only`() {
        var state by mutableStateOf(MeetingDetailUiState(meeting = meeting, summary = meeting.summary))
        val actions = mutableListOf<String>()
        show {
            MeetingDetailContent(meeting.id, state, {}, {}, onPrepareActions = { actions += "prepare" }, onCancelActions = { actions += "cancel" })
        }
        val body = compose.onNode(hasScrollAction())
        body.performScrollToNode(hasText(text(R.string.meeting_actions_extract)))
        node(R.string.meeting_actions_extract).performClick()
        compose.runOnIdle { assertEquals(listOf("prepare"), actions); state = state.copy(actions = MeetingActionPreviewState(MeetingActionPhase.RUNNING)) }
        body.performScrollToNode(hasText(text(R.string.meeting_actions_running)))
        node(R.string.meeting_actions_running).assertIsDisplayed()
        node(CoreR.string.common_cancel).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("prepare", "cancel"), actions)
            state = state.copy(actions = MeetingActionPreviewState(MeetingActionPhase.CANCELLED))
        }
        node(R.string.meeting_actions_cancelled).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { state = state.copy(actions = MeetingActionPreviewState(MeetingActionPhase.FAILED, error = MeetingActionError.EXTRACTION_FAILED)) }
        node(R.string.meeting_actions_failed).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { state = state.copy(actions = MeetingActionPreviewState(MeetingActionPhase.PREVIEW, target, snapshot,
            MeetingActionCandidates(snapshot.source, emptyList()))) }
        node(R.string.meeting_actions_empty).performScrollTo().assertIsDisplayed()
    }

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f), LocalReducedMotion provides true) {
                    content()
                }
            }
        }
    }
    private fun text(id: Int, vararg args: Any): String = ApplicationProvider.getApplicationContext<Application>().getString(id, *args)
    private fun node(id: Int) = compose.onNodeWithText(text(id))
}
