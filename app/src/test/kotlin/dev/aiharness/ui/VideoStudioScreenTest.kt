package dev.aiharness.ui

import android.app.Application
import android.view.MotionEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.device.video.VideoFormat
import dev.aiharness.device.video.VideoJob
import dev.aiharness.device.video.VideoProject
import dev.aiharness.device.video.VideoProjectStore
import dev.aiharness.device.video.VideoSentence
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VideoStudioScreenTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test
    fun onlyCurrentSavedScriptCanBeConfirmedAfterScrollingThroughAllStages() {
        var state by mutableStateOf(stateFor(project))
        val saved = mutableListOf<Pair<Int, String>>()
        val confirmed = mutableListOf<VideoProject>()
        val draft = "Synthetic revised script."
        show {
            VideoStudioContent(
                state, null, "Synthetic voice route",
                actions(
                    saveScript = { current, text ->
                        saved += current.revision to text
                        state = stateFor(current.copy(revision = current.revision + 1, sentences = listOf(sentence.copy(text = text))))
                    },
                    confirm = {
                        confirmed += it
                        state = stateFor(it.copy(confirmed = true))
                    },
                ),
            )
        }
        visible(hasText(text(R.string.video_studio_stage_script)))
        action(R.string.video_studio_confirm_script).assertIsEnabled()
        visible(hasTestTag("video_studio_script")).performTextReplacement(draft)
        visible(hasText(text(R.string.video_studio_stage_narration)))
        action(R.string.video_studio_synthesize_missing).assertIsNotEnabled()
        action(R.string.video_studio_record).assertIsNotEnabled()
        action(R.string.video_studio_import).assertIsNotEnabled()
        action(R.string.video_studio_merge).assertIsNotEnabled()
        visible(hasText(text(R.string.video_studio_stage_visuals)))
        action(R.string.video_studio_ask_visuals).assertIsNotEnabled()
        action(R.string.video_studio_render_frames).assertIsNotEnabled()
        action(R.string.video_studio_render).assertIsNotEnabled()

        action(R.string.video_studio_confirm_script).assertIsNotEnabled().tap()
        compose.runOnIdle { assertTrue(confirmed.isEmpty()) }
        action(R.string.video_studio_save_script).assertIsEnabled().tap()
        action(R.string.video_studio_confirm_script).assertIsEnabled().tap()
        visible(hasText(text(R.string.video_studio_script_confirmed)))
        action(R.string.video_studio_synthesize_missing).assertIsEnabled()
        compose.runOnIdle {
            assertEquals(listOf(7 to draft), saved)
            assertEquals(8, confirmed.single().revision)
            assertEquals(draft, confirmed.single().script)
        }
    }

    @Test
    fun narrationAndVisualActionsWrapAndUseTheirExactTargets() {
        val confirmed = project.copy(confirmed = true)
        var state by mutableStateOf(stateFor(confirmed).copy(code = "// fixture"))
        var job by mutableStateOf<VideoJob?>(null)
        val seen = mutableListOf<String>()
        show(ThemeMode.DARK) {
            VideoStudioContent(
                state, job, "Synthetic voice route",
                actions(
                    importAudio = { id, line -> seen += "import:$id:$line" },
                    stopRecording = {
                        seen += "stop"
                        state = state.copy(recording = "")
                    },
                    retry = { p, line -> seen += "retry:${p.id}:$line" },
                    merge = { seen += "merge:${it.id}" },
                    saveCode = { p, source -> seen += "code:${p.id}:$source" },
                    frames = { seen += "frames:${it.id}" },
                    render = { seen += "render:${it.id}" },
                    open = { file, mime -> seen += "$mime:${file.path}" },
                    cancelJob = {
                        seen += "cancel-job"
                        job = job?.copy(status = "CANCELLED")
                    },
                ),
            )
        }
        visible(hasText(project.path))
        action(R.string.video_studio_import).assertIsEnabled().tap()
        action(R.string.video_studio_retry).tap()
        compose.onNodeWithText(text(R.string.video_studio_retry_title)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.video_studio_retry_body)).assertIsDisplayed()
        dialogAction(R.string.ds_cancel).tap()
        compose.runOnIdle { assertEquals(listOf("import:${project.id}:${sentence.id}"), seen) }
        action(R.string.video_studio_retry).tap()
        dialogAction(R.string.video_studio_retry).tap()

        compose.runOnIdle { state = state.copy(recording = sentence.id, busy = true) }
        action(R.string.video_studio_stop_recording).assertIsNotEnabled().tap()
        action(R.string.video_studio_import).assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(busy = false) }
        action(R.string.video_studio_stop_recording).assertIsEnabled().tap()

        val withAudio = confirmed.copy(sentences = listOf(sentence.copy(audio = "audio/fixture.wav", source = "recording")))
        compose.runOnIdle { state = state.copy(selected = withAudio) }
        action(R.string.video_studio_synthesize).assertIsNotEnabled()
        val merge = action(R.string.video_studio_merge).assertIsEnabled()
        assertWraps(R.string.video_studio_merge)
        merge.tap()

        compose.runOnIdle { state = state.copy(selected = withAudio.copy(durationUs = 2_000_000L)) }
        action(R.string.video_studio_show_code).tap()
        visible(hasTestTag("video_studio_code")).performTextReplacement("// unsaved fixture")
        action(R.string.video_studio_tts_settings).assertIsEnabled()
        action(R.string.video_studio_save_code).assertIsEnabled().tap()
        action(R.string.video_studio_hide_code).tap()
        action(R.string.video_studio_render_frames).assertIsEnabled().tap()
        action(R.string.video_studio_render).assertIsEnabled().tap()

        val output = "out/${"y".repeat(260)}.mp4"
        compose.runOnIdle {
            state = state.copy(selected = state.selected!!.copy(output = output))
            job = VideoJob("fixture", project.id, "RENDERING_VIDEO", message = "Synthetic progress ".repeat(40), progress = 24)
        }
        action(R.string.video_studio_render).assertIsNotEnabled()
        action(R.string.video_studio_cancel_job).assertIsEnabled().tap()
        action(R.string.video_studio_play_output).assertIsEnabled().tap()
        compose.runOnIdle {
            assertEquals(listOf(
                "import:${project.id}:${sentence.id}", "retry:${project.id}:${sentence.id}", "stop",
                "merge:${project.id}", "code:${project.id}:// unsaved fixture", "frames:${project.id}",
                "render:${project.id}", "cancel-job", "video/mp4:${java.io.File(project.path, output).path}",
            ), seen)
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h480dp-mdpi")
    fun projectLibraryKeepsDefaultsAndOnlyExplicitConfirmationTrashesOrRestores() {
        var state by mutableStateOf(VideoStudioViewModel.State(permitted = false, projects = listOf(project)))
        val created = mutableListOf<List<String>>()
        val moved = mutableListOf<String>()
        val restored = mutableListOf<String>()
        show {
            VideoStudioContent(
                state, null, "合成测试状态",
                actions(
                    create = { title, request, width, height, fps -> created += listOf(title, request, width, height, fps) },
                    select = { state = state.copy(selected = project.takeIf { p -> p.id == it }) },
                    trash = {
                        moved += it.id
                        state = state.copy(selected = null, projects = emptyList(), trashed = listOf(VideoProjectStore.TrashEntry("fixture-token", it.title)))
                    },
                    restore = { restored += it },
                ),
            )
        }
        visible(hasText("新建视频工程"))
        action(R.string.video_studio_create).assertIsNotEnabled().tap()
        action(R.string.video_studio_open).assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(permitted = true) }
        action(R.string.video_studio_create).assertIsEnabled().tap()
        action(R.string.video_studio_open).assertIsEnabled().tap()
        visible(hasText("1 · 文案"))
        action(R.string.video_studio_delete).tap()
        dialogAction(R.string.ds_cancel).tap()
        action(R.string.video_studio_delete).tap()
        dismissByBack()
        action(R.string.video_studio_delete).tap()
        dismissByOutsideTouch()
        compose.runOnIdle {
            assertEquals(listOf(listOf("", "", "1920", "1080", "60")), created)
            assertTrue(moved.isEmpty())
            assertTrue(restored.isEmpty())
        }
        action(R.string.video_studio_delete).tap()
        dialogAction(R.string.video_studio_move_to_trash).tap()
        visible(hasTestTag("video_studio_trash")).tap()
        dialogAction(R.string.video_studio_close).tap()
        compose.runOnIdle { assertTrue(restored.isEmpty()) }
        visible(hasTestTag("video_studio_trash")).tap()
        dialogAction(R.string.video_studio_restore).tap()
        compose.runOnIdle {
            assertEquals(listOf(project.id), moved)
            assertEquals(listOf("fixture-token"), restored)
        }
    }

    @Test
    fun cleanupDismissalAlwaysKeepsFilesAndOnlyExplicitChoiceDeletes() {
        val finished = project.copy(cleanupPending = true)
        val files = List(13) { "frames/${"x".repeat(170)}-$it.png (5 KiB)" }
        var state by mutableStateOf(stateFor(finished).copy(cleanup = files))
        var job by mutableStateOf<VideoJob?>(VideoJob("fixture", project.id, "RENDERING_VIDEO"))
        val calls = mutableListOf<Pair<String, Boolean>>()
        show {
            VideoStudioContent(state, job, "Synthetic voice route", actions(cleanup = { p, delete ->
                calls += p.id to delete
                state = state.copy(selected = p.copy(cleanupPending = false))
            }))
        }
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle {
            job = job?.copy(status = "SUCCEEDED")
            state = state.copy(busy = true)
        }
        dialogAction(R.string.video_studio_cleanup_delete).assertIsNotEnabled().tap()
        dialogAction(R.string.video_studio_cleanup_keep).assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(calls.isEmpty())
            state = state.copy(busy = false)
        }
        dismissByBack()
        compose.runOnIdle { state = state.copy(selected = finished) }
        dismissByOutsideTouch()
        compose.runOnIdle { state = state.copy(selected = finished) }
        dialogAction(R.string.video_studio_cleanup_keep).assertIsEnabled().tap()
        compose.runOnIdle {
            assertEquals(List(3) { project.id to false }, calls)
            state = state.copy(selected = finished)
        }
        dialogAction(R.string.video_studio_cleanup_delete).assertIsEnabled().tap()
        compose.runOnIdle { assertEquals(List(3) { project.id to false } + (project.id to true), calls) }
    }

    private fun show(theme: ThemeMode = ThemeMode.LIGHT, body: @Composable () -> Unit) {
        compose.setContent {
            AiHarnessTheme(mode = theme) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) { body() }
            }
        }
    }

    private fun text(id: Int) = ApplicationProvider.getApplicationContext<Application>().getString(id)
    private fun actionMatcher(id: Int) = hasText(text(id)) and hasClickAction()

    private fun action(id: Int) = visible(actionMatcher(id)).also { node ->
        val bounds = node.getUnclippedBoundsInRoot()
        assertTrue(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp, "Touch target: $bounds")
    }

    private fun dialogAction(id: Int) = compose.onNode(actionMatcher(id) and hasAnyDialogAncestor()).assertIsDisplayed()

    private fun hasAnyDialogAncestor() = SemanticsMatcher("descendant of dialog") { node ->
        generateSequence(node.parent) { it.parent }.any { isDialog().matches(it) }
    }

    private fun visible(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        val list = compose.onNode(hasScrollToNodeAction())
        list.performScrollToNode(matcher)
        val node = compose.onNode(matcher).performScrollTo().assertIsDisplayed()
        val bounds = node.getUnclippedBoundsInRoot()
        val viewport = list.getUnclippedBoundsInRoot()
        assertTrue(bounds.left >= viewport.left && bounds.right <= viewport.right, "$bounds outside $viewport")
        assertTrue(bounds.top >= viewport.top && bounds.bottom <= viewport.bottom, "$bounds outside $viewport")
        return node
    }

    private fun assertWraps(id: Int) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(hasText(text(id)) and hasParent(hasClickAction()), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.single().lineCount > 1)
        assertFalse(layouts.single().hasVisualOverflow)
    }

    @Suppress("DEPRECATION")
    private fun dismissByBack() {
        compose.onNode(isDialog()).assertExists()
        compose.runOnIdle { ShadowDialog.getLatestDialog().onBackPressed() }
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    private fun dismissByOutsideTouch() {
        compose.onNode(isDialog()).assertExists()
        compose.runOnIdle {
            val dialog = ShadowDialog.getLatestDialog()
            val downTime = android.os.SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(downTime, downTime, action, -1f, -1f, 0)
                try {
                    dialog.onTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
        }
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    private fun SemanticsNodeInteraction.tap() = performTouchInput { click() }

    private val sentence = VideoSentence("s01", "Synthetic original script.")
    private val project = VideoProject(
        id = "video-1234567890abcdef", title = "Synthetic video project", request = "Synthetic project brief.",
        path = "/fixtures/${"x".repeat(260)}", format = VideoFormat(), revision = 7,
        sentences = listOf(sentence), confirmed = false, phase = "AWAITING_SCRIPT_CONFIRMATION",
        durationUs = 0L, output = "", cleanupPending = false,
    )

    private fun stateFor(project: VideoProject) = VideoStudioViewModel.State(permitted = true, selected = project)

    private fun actions(
        create: (String, String, String, String, String) -> Unit = { _, _, _, _, _ -> unexpected() },
        select: (String?) -> Unit = { unexpected() },
        trash: (VideoProject) -> Unit = { unexpected() },
        restore: (String) -> Unit = { unexpected() },
        saveScript: (VideoProject, String) -> Unit = { _, _ -> unexpected() },
        confirm: (VideoProject) -> Unit = { unexpected() },
        retry: (VideoProject, String) -> Unit = { _, _ -> unexpected() },
        stopRecording: () -> Unit = ::unexpected,
        importAudio: (String, String) -> Unit = { _, _ -> unexpected() },
        merge: (VideoProject) -> Unit = { unexpected() },
        saveCode: (VideoProject, String) -> Unit = { _, _ -> unexpected() },
        frames: (VideoProject) -> Unit = { unexpected() },
        render: (VideoProject) -> Unit = { unexpected() },
        open: (java.io.File, String) -> Unit = { _, _ -> unexpected() },
        cancelJob: () -> Unit = ::unexpected,
        cleanup: (VideoProject, Boolean) -> Unit = { _, _ -> unexpected() },
    ) = VideoStudioActions(
        authorize = ::unexpected, create = create, select = select, trash = trash, restore = restore,
        askAi = { unexpected() }, settings = ::unexpected, saveScript = saveScript, confirm = confirm,
        narrate = { _, _ -> unexpected() }, retry = retry, record = { _, _ -> unexpected() }, stopRecording = stopRecording,
        importAudio = importAudio, play = { unexpected() }, merge = merge, saveCode = saveCode,
        frames = frames, render = render, open = open, cancelJob = cancelJob, cleanup = cleanup,
    )

    private fun unexpected(): Nothing = error("Unexpected video studio callback")
}
