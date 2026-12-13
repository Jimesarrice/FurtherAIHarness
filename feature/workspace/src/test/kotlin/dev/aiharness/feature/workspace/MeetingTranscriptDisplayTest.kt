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
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.workspace.MeetingView
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertNull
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
class MeetingTranscriptDisplayTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `meeting detail shows exact ordered multiline blocks without new actions or separator nodes`() {
        val blocks = listOf("Journal preface", "\n", UTTERANCE, "\n", UTTERANCE, "\n", "Plain tail")
        val transcript = blocks.joinToString("")
        val state = state(transcript)
        val reader = MeetingTranscriptSource { id, text ->
            assertEquals(ID, id)
            assertEquals(transcript, text)
            blocks
        }
        show {
            val body = rememberMeetingTranscriptBlocks(reader, ID, state) { it === state.transcriptRevision }
            MeetingDetailContent(ID, state, {}, {}, transcriptBlocks = body)
        }
        val headingText = ApplicationProvider.getApplicationContext<Application>().getString(R.string.meetings_transcript)
        val transcriptHeading = hasText(headingText) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        compose.onNode(hasScrollAction()).performScrollToNode(transcriptHeading)
        val heading = compose.onNode(transcriptHeading).assertIsDisplayed()
        val preface = compose.onNodeWithText(blocks.first()).assertIsDisplayed().assertHasNoClickAction()
        val duplicates = compose.onAllNodesWithText(UTTERANCE)
        assertEquals(2, duplicates.fetchSemanticsNodes().size)
        val first = duplicates[0].assertHasNoClickAction().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
        val second = duplicates[1].assertHasNoClickAction().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
        val tail = compose.onNodeWithText(blocks.last()).assertHasNoClickAction()
        compose.onNodeWithText("\n").assertDoesNotExist()
        compose.onNodeWithText(transcript).assertDoesNotExist()
        val bounds = listOf(preface, first, second, tail).map { it.getUnclippedBoundsInRoot() }
        assertTrue(heading.getUnclippedBoundsInRoot().bottom <= bounds.first().top)
        assertEquals(1, bounds.map { it.left }.distinct().size)
        // Adjacent blocks occupy consecutive height, including both lines in each utterance.
        bounds.zipWithNext().forEach { (before, after) -> assertEquals(before.bottom, after.top) }
    }

    @Test fun `fallback survives stale async returns across replacement and reopening`() {
        val transcript = "plain\n$UTTERANCE"
        val changed = "revision\n$UTTERANCE"
        val calls = mutableListOf<Pending>()
        fun activate() = MeetingTranscriptSource { id, text ->
            assertEquals(ID, id)
            suspendCoroutine { continuation -> calls += Pending(text, continuation) }
        }
        var state by mutableStateOf(MeetingDetailUiState())
        var reader by mutableStateOf<MeetingTranscriptSource?>(activate())
        show {
            val body = rememberMeetingTranscriptBlocks(reader, ID, state) { it === state.transcriptRevision }
            MeetingTranscriptSection("Transcript", state.meeting?.transcript.orEmpty(), body)
        }
        compose.runOnIdle {
            assertTrue(calls.isEmpty())
            state = state(transcript)
        }
        compose.onNodeWithText(transcript).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(transcript, calls.single().text)
            state = state(changed)
        }
        compose.onNodeWithText(changed).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(changed, calls[1].text)
            calls[0].answer(listOf("plain", "\n", UTTERANCE))
            calls[1].answer(listOf("revision", "\n", UTTERANCE))
        }
        compose.onNodeWithText("revision").assertIsDisplayed()
        compose.onNodeWithText("plain").assertDoesNotExist()
        compose.runOnIdle { state = state(changed) } // Identical text, new transcript occurrence.
        compose.onNodeWithText(changed).assertIsDisplayed()
        compose.onNodeWithText("revision").assertDoesNotExist()
        compose.runOnIdle { reader = null }
        compose.onNodeWithText(changed).assertIsDisplayed()
        compose.runOnIdle { reader = activate() }
        compose.onNodeWithText(changed).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(transcript, changed, changed, changed), calls.map { it.text })
            calls[2].answer(listOf("revision", "\n", UTTERANCE)) // Old activation returns identical text.
            calls[3].answer(null) // Current proof is unavailable.
        }
        compose.onNodeWithText(changed).assertIsDisplayed().assertHasNoClickAction()
        compose.onNodeWithText(UTTERANCE).assertDoesNotExist()
    }

    @Test fun `invalid or excessive blocks leave the complete original text path available`() {
        assertNull(transcriptBodyBlocks("verbatim\nend", listOf("almost", "\n", "end")))
        assertNull(transcriptBodyBlocks("verbatim\nend", listOf("verbatim", "\nend")))
        val large = List(2_000) { "line $it" }
        val blocks = large.flatMapIndexed { i, line -> if (i == 0) listOf(line) else listOf("\n", line) }
        assertNull(transcriptBodyBlocks(large.joinToString("\n"), blocks))
        // Exercise the UI over the layout budget, not thousands of Compose nodes.
        val display = large.take(65)
        val transcript = display.joinToString("\n")
        val state = state(transcript)
        val source = MeetingTranscriptSource { _, _ -> blocks.take(129) }
        show {
            val body = rememberMeetingTranscriptBlocks(source, ID, state) { it === state.transcriptRevision }
            MeetingTranscriptSection("Transcript", transcript, body)
        }
        compose.onNodeWithText(transcript).assertExists().assertHasNoClickAction()
        compose.onNodeWithText(display.last()).assertDoesNotExist()
    }

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f), content = content)
            }
        }
    }

    private fun state(transcript: String) = MeetingDetailUiState(
        meeting = MeetingView(ID, "Synthetic meeting", transcript, ""),
    )

    private data class Pending(val text: String, val continuation: Continuation<List<String>?>) {
        fun answer(blocks: List<String>?) = continuation.resume(blocks)
    }

    private companion object {
        const val ID = "meeting-mt9o"
        const val UTTERANCE = "Speaker: café\nsecond line"
    }
}
