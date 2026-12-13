package dev.aiharness.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.device.video.VideoChatRequest
import kotlin.test.assertEquals
import kotlin.test.assertTrue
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
class ChatDialogsTest {
    private val compose = createRobolectricComposeRule()

    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() { RuntimeEnvironment.setFontScale(2f) }
    }).around(compose)

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h480dp-mdpi")
    fun videoBusyDisablesActionsAndPendingLaunchesOnlyDisableTheirOwnConfirm() {
        var request by mutableStateOf(videoRequest("record"))
        var busy by mutableStateOf(true)
        var recording by mutableStateOf(false)
        var awaitingPermission by mutableStateOf(false)
        var awaitingPicker by mutableStateOf(false)
        val calls = mutableListOf<String>()
        show {
            VideoChatDialogContent(
                request = request,
                isRecording = recording,
                busy = busy,
                awaitingAudioPicker = awaitingPicker,
                awaitingMicrophonePermission = awaitingPermission,
                error = "合成错误：原始音频保留",
                onCancel = { if (!busy) calls += "cancel:${request.id}" },
                onConfirm = { calls += "confirm:${request.id}" },
            )
        }
        visibleAction("video-chat-confirm").assertIsNotEnabled().tap()
        visibleAction("video-chat-cancel").assertIsNotEnabled().tap()
        compose.onNodeWithTag("video-chat-busy").assertExists()
        dismissByBack()
        compose.onNode(isDialog()).assertExists()

        compose.runOnIdle {
            assertTrue(calls.isEmpty())
            busy = false
            awaitingPermission = true
        }
        compose.onNodeWithText("开始录音").assertIsDisplayed()
        visibleAction("video-chat-confirm").assertIsNotEnabled()
        visibleAction("video-chat-cancel").assertIsEnabled()
        compose.runOnIdle {
            awaitingPermission = false
            awaitingPicker = true
            recording = true
        }
        compose.onNodeWithText("停止并保存").assertIsDisplayed()
        compose.onNodeWithText("正在录音…").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("合成错误：原始音频保留").performScrollTo().assertIsDisplayed()
        visibleAction("video-chat-confirm").assertIsEnabled().tap()

        compose.runOnIdle {
            request = videoRequest("import")
            recording = false
        }
        compose.onNodeWithText("选择音频文件").assertIsDisplayed()
        visibleAction("video-chat-confirm").assertIsNotEnabled().tap()
        visibleAction("video-chat-cancel").assertIsEnabled().tap()
        compose.runOnIdle {
            awaitingPicker = false
            awaitingPermission = true
        }
        visibleAction("video-chat-confirm").assertIsEnabled().tap()
        compose.runOnIdle { assertEquals(listOf("confirm:record", "cancel:import", "confirm:import"), calls) }
    }

    @Test
    fun videoLongDynamicTextScrollsAndBothWrappedActionsRemainReachable() {
        val request = videoRequest("approve").copy(
            title = "Synthetic confirmation title",
            body = "A sentence from the synthetic script.\n".repeat(30),
            positive = "Approve exactly this version of the synthetic script",
        )
        val calls = mutableListOf<String>()
        show(ThemeMode.DARK) {
            VideoChatDialogContent(
                request, false, false, true, true, "",
                onCancel = { calls += "cancel" }, onConfirm = { calls += "approve" },
            )
        }
        compose.onNodeWithText(request.title).assertIsDisplayed()
        val cancel = visibleAction("video-chat-cancel")
        val confirm = visibleAction("video-chat-confirm").assertIsEnabled()
        assertTrue(confirm.getUnclippedBoundsInRoot().top >= cancel.getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithText(request.positive).assertExists()
        assertScrollable("video-chat-body")
        confirm.tap()
        cancel.tap()
        compose.runOnIdle { assertEquals(listOf("approve", "cancel"), calls) }
    }

    @Test
    fun documentPreviewRespectsLoadingExtractionAndPageErrorsWhileCancelStaysAvailable() {
        var loading by mutableStateOf(true)
        var extracting by mutableStateOf(false)
        var hasBrowser by mutableStateOf(false)
        var pageError by mutableStateOf<String?>(null)
        var extractionError by mutableStateOf<String?>(null)
        val calls = mutableListOf<String>()
        show {
            MediaProviderDocsContent(
                host = "fixture.invalid", preview = null, loading = loading, extracting = extracting,
                pageError = pageError, extractionError = extractionError, hasBrowser = hasBrowser,
                onCancel = { calls += "cancel" }, onReturnToDocument = { error("No preview") },
                onConfirmImport = { error("Unconfirmed document") }, onReload = { calls += "reload" },
                onPreview = { calls += "preview"; extracting = true },
                document = { SyntheticDocument(it) },
            )
        }
        visibleAction("media-docs-preview").assertIsNotEnabled().tap()
        compose.runOnIdle { loading = false }
        visibleAction("media-docs-preview").assertIsNotEnabled().tap()
        compose.runOnIdle {
            hasBrowser = true
            pageError = "Synthetic page error"
        }
        visibleAction("media-docs-preview").assertIsNotEnabled().tap()
        visibleAction("media-docs-reload").assertIsEnabled().tap()
        compose.runOnIdle {
            pageError = null
            extractionError = "Synthetic extraction error"
        }
        visibleAction("media-docs-preview").assertIsEnabled().tap()
        compose.onNodeWithText(text(R.string.media_provider_docs_reading)).assertIsDisplayed()
        visibleAction("media-docs-preview").assertIsNotEnabled().tap()
        compose.onNodeWithTag("media-docs-confirm").assertDoesNotExist()
        visibleAction("media-docs-cancel").assertIsEnabled().tap()
        compose.runOnIdle { assertEquals(listOf("reload", "preview", "cancel"), calls) }
    }

    @Test
    fun fullScreenDocumentPreviewScrollsAndOnlyExplicitConfirmReturnsText() {
        val document = "Synthetic documentation line.\n".repeat(30) + "End of document."
        var open by mutableStateOf(true)
        var preview by mutableStateOf<String?>(null)
        val results = mutableListOf<String?>()
        show {
            if (open) MediaProviderDocsContent(
                host = "fixture.invalid", preview = preview, loading = false, extracting = false,
                pageError = null, extractionError = null, hasBrowser = true,
                onCancel = { results += null; open = false },
                onReturnToDocument = { preview = null },
                onConfirmImport = { results += checkNotNull(preview); open = false },
                onReload = { error("No page error") },
                onPreview = { preview = document },
                document = { SyntheticDocument(it) },
            )
        }
        val pane = compose.onNodeWithTag("synthetic-document").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(pane.right - pane.left >= 280.dp && pane.bottom - pane.top >= 160.dp, "Reading viewport: $pane")
        visibleAction("media-docs-preview").tap()
        compose.onNodeWithTag("synthetic-document").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.media_provider_docs_privacy_hint)).assertIsDisplayed()
        compose.runOnIdle { assertTrue(results.isEmpty()) }
        assertScrollable("media-docs-preview-body")
        val cancel = visibleAction("media-docs-cancel")
        val confirm = visibleAction("media-docs-confirm")
        assertTrue(confirm.getUnclippedBoundsInRoot().top >= cancel.getUnclippedBoundsInRoot().bottom)
        visibleAction("media-docs-return").tap()
        compose.onNodeWithTag("synthetic-document").assertIsDisplayed()
        compose.onNodeWithTag("media-docs-confirm").assertDoesNotExist()
        compose.runOnIdle { assertTrue(results.isEmpty()) }

        visibleAction("media-docs-preview").tap()
        dismissByBack()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf<String?>(null), results)
            preview = null
            open = true
        }
        visibleAction("media-docs-preview").tap()
        visibleAction("media-docs-cancel").tap()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf<String?>(null, null), results)
            preview = null
            open = true
        }
        visibleAction("media-docs-preview").tap()
        visibleAction("media-docs-confirm").assertIsEnabled().tap()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(null, null, document), results) }
    }

    private fun show(theme: ThemeMode = ThemeMode.LIGHT, content: @Composable () -> Unit) {
        compose.setContent {
            AiHarnessTheme(mode = theme, content = content)
        }
    }

    private fun text(id: Int) = ApplicationProvider.getApplicationContext<Application>().getString(id)

    private fun visibleAction(tag: String) = compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().also { node ->
        val bounds = node.getUnclippedBoundsInRoot()
        assertTrue(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp, "Touch target: $bounds")
    }

    private fun assertScrollable(tag: String) {
        val body = compose.onNodeWithTag(tag)
        body.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 120f) }
        assertTrue(body.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f)
    }

    @Suppress("DEPRECATION")
    private fun dismissByBack() = compose.runOnIdle { ShadowDialog.getLatestDialog().onBackPressed() }

    private fun SemanticsNodeInteraction.tap() = performTouchInput { click() }

    @Composable
    private fun SyntheticDocument(modifier: Modifier) {
        assertEquals(2f, LocalDensity.current.fontScale, "Dialog font scale")
        Box(modifier.testTag("synthetic-document"))
    }

    private fun videoRequest(type: String) = VideoChatRequest(
        id = type, sessionId = "fixture-session", type = type, title = "Synthetic title", body = "Synthetic body.",
    )
}
