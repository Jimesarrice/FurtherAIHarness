package dev.aiharness.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import dev.aiharness.core.data.todo.*
import dev.aiharness.core.engine.SpeechSynthesisService
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.workspace.InMemoryWorkspaceStore
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.feature.workspace.*
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingPlaybackUiTest {
    private val compose = createRobolectricComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() { RuntimeEnvironment.setFontScale(2f) }
    }).around(compose)

    @Test fun `no available archive keeps exact plain timestamps in both sections`() {
        show(null)
        compose.onNodeWithTag("meeting-play-original").assertIsNotEnabled()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(MINUTES))
        compose.onNodeWithText(MINUTES).assertIsDisplayed().assertHasNoClickAction()
        compose.onNode(hasScrollAction()).performScrollToNode(androidx.compose.ui.test.hasText(ROW))
        compose.onNodeWithText(ROW).assertIsDisplayed().assertHasNoClickAction()
        compose.onNodeWithTag("playback-status").assertDoesNotExist()
        compose.onNodeWithTag("playback-toggle").assertDoesNotExist()
    }

    @Test fun `checking then playing exposes progress and labeled controls at 320dp and 2x font`() {
        val page = Page()
        show(page)
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("playback-minutes-0"))
        val timestamp = compose.onNodeWithTag("playback-minutes-0")
        timestamp.assertIsDisplayed().assertHasClickAction().performClick()
        compose.onNodeWithText("Verifying the original recording clip…").assertIsDisplayed()
        compose.onNodeWithTag("playback-toggle").assertDoesNotExist()
        compose.runOnIdle { page.reply.complete(MeetingPlaybackState(block = 0, durationMs = 3000, playing = true)) }
        timestamp.assertIsSelected()
        val seek = compose.onNodeWithContentDescription("Clip playback position").assertIsDisplayed()
        val rewind = compose.onNodeWithContentDescription("Go back 10 seconds").assertIsDisplayed()
        val pause = compose.onNodeWithContentDescription("Pause").assertIsDisplayed()
        val forward = compose.onNodeWithContentDescription("Go forward 10 seconds").assertIsDisplayed()
        val bounds = listOf(rewind, pause, forward).map { it.getUnclippedBoundsInRoot() }
        assertTrue(bounds.first().left >= 0.dp && bounds.last().right <= 320.dp)
        assertTrue(bounds.zipWithNext().all { (a, b) -> a.right <= b.left })
        assertTrue(seek.getUnclippedBoundsInRoot().bottom <= bounds.first().top)
        seek.performSemanticsAction(SemanticsActions.SetProgress) { it(1200f) }
        rewind.performClick()
        forward.performClick()
        pause.performClick()
        compose.onNodeWithTag("playback-toggle").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(0), page.clicks)
            assertEquals(listOf(1200, -10_000, 10_000), page.commands)
            assertTrue(!page.state.value.playing)
        }
    }

    @Test fun `utterance opens verification and an integrity failure has a readable reason but no player`() {
        val page = Page()
        show(page)
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("playback-utterance-0"))
        compose.onNodeWithContentDescription("Play original recording, $STAMP").assertHasClickAction().performClick()
        compose.runOnIdle { page.reply.complete(MeetingPlaybackState(problem = MeetingPlaybackProblem.INTEGRITY)) }
        compose.onNodeWithText("This clip failed its integrity check and cannot be played.").assertIsDisplayed()
        compose.onNodeWithTag("playback-toggle").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(0), page.clicks) }
    }

    @Test fun `archive lost after opening leaves a reason and replaces both actions with plain text`() {
        val page = Page()
        show(page)
        compose.onNodeWithTag("meeting-play-original").assertIsDisplayed().performClick()
        compose.runOnIdle {
            page.reply.complete(MeetingPlaybackState(problem = MeetingPlaybackProblem.MISSING, missingBlocks = setOf(0)))
        }
        compose.onNodeWithText("The original clip is missing. Its timestamp is now plain text.").assertIsDisplayed()
        compose.onNodeWithTag("meeting-play-original").assertIsNotEnabled()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(MINUTES))
        compose.onNodeWithText(MINUTES).assertHasNoClickAction()
        compose.onNode(hasScrollAction()).performScrollToNode(androidx.compose.ui.test.hasText(ROW))
        compose.onNodeWithText(ROW).assertHasNoClickAction()
        compose.onNodeWithTag("playback-utterance-0").assertDoesNotExist()
    }

    private fun show(page: Page?) {
        val source = object : MeetingTranscriptSource, MeetingPlaybackSource {
            override suspend fun read(meetingId: String, expectedTranscript: String) = listOf(ROW)
            override suspend fun openPlayback(meetingId: String, transcript: String) = page
        }
        lateinit var model: MeetingDetailViewModel
        compose.runOnUiThread {
            model = MeetingDetailViewModel(SavedStateHandle(mapOf("meetingId" to ID)),
                InMemoryWorkspaceStore(meetings = listOf(MeetingView(ID, "Meeting", ROW, MINUTES))),
                DocumentAiRunner { error("Summary generation not requested") },
                object : SpeechSynthesisService {
                    override suspend fun isAvailable() = false
                    override suspend fun synthesize(text: String, voice: String?) = error("Not requested")
                },
                object : MeetingActionExtractor {
                    override suspend fun prepare(): PreparedMeetingActionExtraction = error("Not requested")
                }, UnusedTodos)
        }
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    MeetingDetailScreen(ID, viewModel = model, transcriptSource = source)
                }
            }
        }
    }

    private class Page : MeetingPlaybackPage {
        override val blocks = listOf(ROW)
        override val playableBlocks = setOf(0)
        override val state = MutableStateFlow(MeetingPlaybackState())
        val reply = CompletableDeferred<MeetingPlaybackState>()
        val clicks = mutableListOf<Int>()
        val commands = mutableListOf<Int>()
        override suspend fun playBlock(index: Int) {
            clicks += index
            state.value = MeetingPlaybackState(checking = true)
            state.value = reply.await()
        }
        override fun toggle() { state.value = state.value.copy(playing = !state.value.playing) }
        override fun seek(positionMs: Int) { commands += positionMs }
        override fun skip(deltaMs: Int) { commands += deltaMs }
        override fun close() { state.value = MeetingPlaybackState(closed = true) }
    }

    private object UnusedTodos : TodoRepository {
        override fun observeTodos() = flowOf(emptyList<Todo>())
        override fun observeTrash() = flowOf(emptyList<Todo>())
        override suspend fun get(id: String, includeDeleted: Boolean): Todo? = null
        override suspend fun create(details: TodoDetails) = error("Not requested")
        override suspend fun update(id: String, expectedVersion: Long, details: TodoDetails) = error("Not requested")
        override suspend fun complete(id: String, expectedVersion: Long) = error("Not requested")
        override suspend fun softDelete(id: String, expectedVersion: Long) = error("Not requested")
        override suspend fun restore(id: String, expectedVersion: Long) = error("Not requested")
        override suspend fun undo(id: String, token: String, expectedVersion: Long?) = error("Not requested")
        override suspend fun queryPage(scope: TodoQueryScope, offset: Int, limit: Int) = error("Not requested")
    }

    private companion object {
        const val ID = "meeting-b4"
        const val STAMP = "[00:00:01–00:00:04]"
        const val ROW = "$STAMP Speaker: sample"
        const val MINUTES = "Decision；原音频时间戳：$STAMP"
    }
}
