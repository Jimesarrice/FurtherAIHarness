package dev.aiharness.feature.workspace

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.core.workspace.WorkspaceDoc
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkspaceDetailTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun documentDockStaysReachableAndRoutesEveryExportAndAiAction() {
        val lastLine = "End of the synthetic document."
        val contents = (List(24) { "Synthetic paragraph ${it + 1}." } + lastLine).joinToString("\n\n")
        val fixture = WorkspaceDoc("fixture", "Synthetic/A\\B:C*D?E\"F<G>H|.md", contents, 0L, version = 7)
        var state by mutableStateOf(DocumentUiState(doc = fixture, content = contents, savedVersion = fixture.version))
        val actions = mutableListOf<String>()
        val exports = mutableListOf<Pair<DocumentExport, String>>()
        show {
            DocumentDetailContent(
                documentId = fixture.id,
                state = state,
                actions = DocumentDetailActions(
                    onContentChange = { state = state.copy(content = it) },
                    onSave = { actions += "save:${state.content}" },
                    onExport = { format, filename -> exports += format to filename },
                    onContinue = { actions += "continue" },
                    onPolish = { actions += "polish" },
                    onApplyPolished = { actions += "apply" },
                    onCancelPolished = { actions += "cancel" },
                ),
            )
        }
        compose.onNodeWithText(text(R.string.document_version, 7)).assertIsDisplayed()
        val dock = compose.onNodeWithTag("workspace-detail-actions")
        val initialDock = dock.getUnclippedBoundsInRoot()
        val lastParagraph = compose.onNodeWithText(lastLine).performScrollTo().assertIsDisplayed()
        assertTrue(lastParagraph.getUnclippedBoundsInRoot().bottom <= initialDock.top)
        listOf(R.string.document_save, R.string.document_edit, R.string.document_export_menu, R.string.document_ai_menu)
            .forEach { node(it).assertDockTarget() }
        assertEquals(initialDock, dock.getUnclippedBoundsInRoot())

        val expected = listOf(
            Triple(R.string.document_export, DocumentExport.MD, "Synthetic_A_B_C_D_E_F_G_H_.md"),
            Triple(R.string.document_export_txt, DocumentExport.TXT, "Synthetic_A_B_C_D_E_F_G_H_.txt"),
            Triple(R.string.document_export_docx, DocumentExport.DOCX, "Synthetic_A_B_C_D_E_F_G_H_.docx"),
            Triple(R.string.document_export_pdf, DocumentExport.PDF, "Synthetic_A_B_C_D_E_F_G_H_.pdf"),
        )
        expected.forEach { (label, _, _) ->
            node(R.string.document_export_menu).performClick()
            node(label).performScrollTo().assertIsDisplayed().assertHasClickAction().performClick()
            node(label).assertDoesNotExist()
        }
        listOf(R.string.document_ai_continue, R.string.document_ai_polish).forEach { label ->
            node(R.string.document_ai_menu).performClick()
            node(label).performScrollTo().assertIsDisplayed().performClick()
        }
        node(R.string.document_edit).performClick()
        val editor = compose.onNodeWithTag("document-editor").assertIsDisplayed()
        assertTrue(editor.getUnclippedBoundsInRoot().bottom <= dock.getUnclippedBoundsInRoot().top)
        editor.performTextReplacement("Unsaved draft fixture")
        node(R.string.document_preview).assertDockTarget().performClick()
        compose.onNodeWithText("Unsaved draft fixture").assertIsDisplayed()
        node(R.string.document_save).performClick()
        compose.runOnIdle {
            assertEquals(expected.map { (_, format, filename) -> format to filename }, exports)
            assertEquals(listOf("continue", "polish", "save:Unsaved draft fixture"), actions)
        }
    }

    @Test
    fun documentBusyBlocksItsOwnActionsAndCancelPolishPreservesDraft() {
        val original = "Original synthetic draft."
        val polished = "Polished synthetic draft."
        var state by mutableStateOf(DocumentUiState(content = original, savedVersion = 3))
        val actions = mutableListOf<String>()
        show {
            DocumentDetailContent(
                documentId = "fixture",
                state = state,
                actions = DocumentDetailActions(
                    onContentChange = { actions += "edit" },
                    onSave = { actions += "save" },
                    onExport = { _, _ -> actions += "export" },
                    onContinue = { actions += "continue" },
                    onPolish = { actions += "polish" },
                    onApplyPolished = {
                        actions += "apply"
                        state = state.copy(content = requireNotNull(state.pendingPolished), pendingPolished = null)
                    },
                    onCancelPolished = {
                        actions += "cancel"
                        state = state.copy(pendingPolished = null)
                    },
                ),
            )
        }
        node(R.string.document_ai_menu).performClick()
        compose.runOnIdle { state = state.copy(aiRunning = true, saving = true) }
        node(R.string.document_ai_continue).assertIsNotEnabled().performTouchInput { click() }
        node(R.string.document_ai_polish).assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertTrue(actions.isEmpty()) }
        // Touch outside the popup to dismiss without selecting an action.
        node(R.string.document_save).performTouchInput { click() }
        node(R.string.document_ai_menu).assertIsNotEnabled()
        node(R.string.document_save).assertIsNotEnabled().performTouchInput { click() }
        node(R.string.document_ai_running).assertIsDisplayed()
        node(R.string.document_saving).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(actions.isEmpty())
            state = state.copy(aiRunning = false, saving = false, loading = true)
        }
        node(R.string.document_loading).assertIsDisplayed()
        node(R.string.document_save).assertIsNotEnabled().performTouchInput { click() }
        compose.onNodeWithText(original).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(actions.isEmpty())
            state = state.copy(loading = false, pendingPolished = polished)
        }
        node(R.string.document_polish_title).assertIsDisplayed()
        node(CoreR.string.common_cancel).assertIsDisplayed().performClick()
        node(R.string.document_polish_title).assertDoesNotExist()
        compose.onNodeWithText(original).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf("cancel"), actions)
            assertEquals(3, state.savedVersion)
            state = state.copy(pendingPolished = polished)
        }
        node(R.string.document_polish_apply).assertIsDisplayed().performClick()
        compose.onNodeWithText(polished).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf("cancel", "apply"), actions)
            assertEquals(3, state.savedVersion)
        }
    }

    @Test
    fun meetingSectionsAreReachableAtLargeFontAndBusyDoesNotGenerateOrSpeak() {
        val meeting = MeetingView(
            id = "fixture", title = "Synthetic meeting", summary = "Synthetic decision: add regression tests.",
            transcript = "Fixture transcript: the team discussed layout and approved the plan.",
        )
        var state by mutableStateOf(MeetingDetailUiState(meeting = meeting, summary = meeting.summary))
        val actions = mutableListOf<String>()
        show(ThemeMode.DARK) {
            MeetingDetailContent(meeting.id, state, { actions += "generate" }, { actions += "speak" })
        }
        val body = compose.onNodeWithTag("meeting-detail-body")
        body.performScrollToNode(hasTestTag("meeting-play-original"))
        compose.onNodeWithTag("meeting-play-original").assertIsNotEnabled()
        node(CoreR.string.s7_meeting_recording_unavailable).assertIsDisplayed()
        body.performScrollToNode(hasTestTag("meeting-detail-calendar"))
        compose.onNodeWithTag("meeting-detail-calendar").assertIsNotEnabled()
        body.performScrollToNode(hasTestTag("meeting-detail-transcript"))
        compose.onNodeWithTag("meeting-detail-transcript").assertIsDisplayed().assertHasClickAction().performClick()
        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        compose.onNode(hasText(text(R.string.meetings_transcript)) and heading).assertIsDisplayed()
        compose.onNodeWithText(meeting.transcript).assertIsDisplayed()
        body.performScrollToNode(hasTestTag("meeting-detail-summary"))
        compose.onNodeWithTag("meeting-detail-summary").performClick()
        compose.onNode(hasText(text(R.string.meetings_summary)) and heading).assertIsDisplayed()
        compose.onNodeWithText(meeting.summary).assertIsDisplayed()

        fun action(id: Int): SemanticsNodeInteraction {
            body.performScrollToNode(hasText(text(id)))
            return node(id).assertIsDisplayed().assertHasClickAction().also {
                val bounds = it.getUnclippedBoundsInRoot()
                assertTrue(bounds.bottom - bounds.top >= 48.dp && bounds.right - bounds.left >= 48.dp)
                assertTrue(bounds.left >= 0.dp && bounds.right <= 320.dp)
            }
        }
        action(R.string.meetings_generate_summary).performClick()
        action(R.string.meetings_read_summary).performClick()
        compose.runOnIdle { state = state.copy(generating = true, speaking = true) }
        action(R.string.meetings_generate_summary).assertIsNotEnabled().performTouchInput { click() }
        action(R.string.meetings_read_summary).assertIsNotEnabled().performTouchInput { click() }
        body.performScrollToNode(hasText(text(R.string.meetings_generating)))
        node(R.string.meetings_generating).assertIsDisplayed()
        body.performScrollToNode(hasText(text(R.string.meetings_speaking)))
        node(R.string.meetings_speaking).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf("generate", "speak"), actions)
            state = state.copy(generating = false, speaking = false, summary = "", error = MeetingDetailError.TTS_FAILED)
        }
        body.performScrollToNode(hasText(text(R.string.meetings_no_summary)))
        node(R.string.meetings_no_summary).assertIsDisplayed()
        body.performScrollToNode(hasText(text(R.string.meetings_error_tts)))
        node(R.string.meetings_error_tts).assertIsDisplayed()
        // The old read action still reaches the callback with no summary (VM falls back to the transcript).
        action(R.string.meetings_read_summary).performClick()
        compose.runOnIdle { assertEquals(listOf("generate", "speak", "speak"), actions) }
    }

    private fun show(mode: ThemeMode = ThemeMode.LIGHT, content: @Composable () -> Unit) {
        compose.setContent {
            AiHarnessTheme(mode = mode) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                    content()
                }
            }
        }
    }

    private fun text(id: Int, vararg args: Any): String =
        ApplicationProvider.getApplicationContext<Application>().getString(id, *args)

    private fun node(id: Int) = compose.onNodeWithText(text(id))

    private fun SemanticsNodeInteraction.assertDockTarget(): SemanticsNodeInteraction {
        assertIsDisplayed().assertHasClickAction()
        val bounds = getUnclippedBoundsInRoot()
        val dock = compose.onNodeWithTag("workspace-detail-actions").getUnclippedBoundsInRoot()
        assertTrue(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp)
        assertTrue(bounds.left >= dock.left && bounds.right <= dock.right)
        assertTrue(bounds.top >= dock.top && bounds.bottom <= dock.bottom)
        return this
    }
}
