package dev.aiharness.ui.settings

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.device.StreamingSpeechDownload
import dev.aiharness.device.ZipformerSileroSizes
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import dev.aiharness.ui.createRobolectricComposeRule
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
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StreamingSpeechModelsSectionTest {
    private val compose = createRobolectricComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() { RuntimeEnvironment.setFontScale(2f) }
    }).around(compose)

    @Test fun narrowScreenShowsSizeAndRequiresAnExplicitConfirmation() {
        val fixture = Fixture()
        show(fixture, ThemeMode.DARK)
        val sizeLabel = "Zipformer + Silero: about 201 MB total (Zipformer 199 MB + Silero 2.3 MB)"
        val size = compose.onNodeWithText(sizeLabel).performScrollTo().assertIsDisplayed()
        val layout = mutableListOf<TextLayoutResult>()
        val getLayout = size.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!
        compose.runOnIdle { assertTrue(getLayout(layout)) }
        assertTrue(layout.single().lineCount > 1)
        assertTrue(!layout.single().hasVisualOverflow)
        compose.runOnIdle { assertEquals(0, fixture.starts) }

        openConfirmation()
        compose.onNode(hasText(sizeLabel) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        val confirm = visibleButton("streaming-models-confirm").assertIsEnabled()
        visibleButton("streaming-models-dismiss").performTouchInput { click() }
        confirm.assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, fixture.starts) }

        openConfirmation()
        val approve = visibleButton("streaming-models-confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        compose.runOnIdle {
            approve()
            approve() // The same approval cannot be consumed twice, even before recomposition.
            assertEquals(1, fixture.starts)
        }
        confirm.assertDoesNotExist()
    }

    @Test fun legacyBusyNeverShowsStreamingProgressOrCancellationAndBothReadyAndBusyBlockStart() {
        val fixture = Fixture()
        fixture.running.value = true
        val ready = CompletableDeferred<Boolean>()
        fixture.check = { ready.await() }
        show(fixture)
        status(R.string.settings_streaming_models_other_busy)
        download().assertIsNotEnabled().performTouchInput { click() }
        cancel().assertDoesNotExist()
        compose.runOnIdle { fixture.running.value = false }
        status(R.string.settings_streaming_models_checking)
        download().assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { ready.complete(true) }
        status(R.string.settings_streaming_models_ready)
        download().assertIsNotEnabled().performTouchInput { click() }
        compose.onNodeWithTag("streaming-models-confirm").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, fixture.checks)
            assertEquals(0, fixture.starts)
            assertEquals(0, fixture.cancels)
        }
    }

    @Test fun backgroundAndLeavingDiscardApprovalAndReturningChecksAgain() {
        val fixture = Fixture()
        show(fixture)
        openConfirmation()
        var staleApprove = visibleButton("streaming-models-confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        compose.runOnIdle {
            fixture.lifecycle.currentState = Lifecycle.State.STARTED
            staleApprove()
            assertEquals(0, fixture.starts)
        }
        compose.onNodeWithTag("streaming-models-confirm").assertDoesNotExist()
        compose.runOnIdle { fixture.lifecycle.currentState = Lifecycle.State.RESUMED }
        status(R.string.settings_streaming_models_missing)
        openConfirmation()
        staleApprove = visibleButton("streaming-models-confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        compose.runOnIdle { fixture.visible.value = false }
        compose.onNodeWithTag("streaming-models-confirm").assertDoesNotExist()
        compose.runOnIdle {
            staleApprove()
            assertEquals(0, fixture.starts)
            fixture.visible.value = true
        }
        status(R.string.settings_streaming_models_missing)
        compose.runOnIdle { assertEquals(3, fixture.checks) }
    }

    @Test fun streamingOwnsItsCancelAndOnlyTerminalChangesRecheckReadiness() {
        val fixture = Fixture()
        show(fixture)
        openConfirmation()
        // Simulate a competing legacy operation claiming the shared slot as the sheet is open.
        compose.runOnIdle { fixture.running.value = true }
        visibleButton("streaming-models-confirm").assertIsNotEnabled().performTouchInput { click() }
        visibleButton("streaming-models-dismiss").performClick()
        compose.runOnIdle {
            assertEquals(0, fixture.starts)
            fixture.state.value = StreamingSpeechDownload.Downloading(0, 5)
        }
        status(R.string.settings_streaming_models_downloading, 0, 5)
        download().assertIsNotEnabled()
        compose.runOnIdle { fixture.state.value = StreamingSpeechDownload.Downloading(4, 5) }
        status(R.string.settings_streaming_models_downloading, 4, 5)
        cancel().performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, fixture.checks)
            assertEquals(1, fixture.cancels)
            fixture.running.value = false
            fixture.state.value = StreamingSpeechDownload.Cancelled()
        }
        status(R.string.settings_streaming_models_cancelled)
        download().assertIsEnabled()
        compose.runOnIdle { fixture.state.value = StreamingSpeechDownload.Failed() }
        status(R.string.settings_streaming_models_failed)
        download().assertIsEnabled()
        val ready = CompletableDeferred<Boolean>()
        compose.runOnIdle {
            fixture.check = { ready.await() }
            fixture.state.value = StreamingSpeechDownload.Completed()
        }
        status(R.string.settings_streaming_models_checking)
        download().assertIsNotEnabled()
        compose.runOnIdle { ready.complete(true) }
        status(R.string.settings_streaming_models_ready)
        cancel().assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(4, fixture.checks)
            assertEquals(0, fixture.starts)
        }
    }

    @Test fun unavailableManifestDisablesEntryWithoutCheckingStorage() {
        val fixture = Fixture(sizes = null)
        show(fixture)
        status(R.string.settings_streaming_models_unavailable)
        download().assertIsNotEnabled().performTouchInput { click() }
        compose.onNodeWithTag("streaming-models-confirm").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, fixture.checks)
            assertEquals(0, fixture.starts)
        }
    }

    private fun show(fixture: Fixture, mode: ThemeMode = ThemeMode.LIGHT) {
        compose.runOnIdle { fixture.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides fixture) {
                AiHarnessTheme(mode = mode) {
                    assertEquals(2f, LocalDensity.current.fontScale)
                    GroupedList {
                        item {
                            if (fixture.visible.value) StreamingSpeechModelsSection(
                                fixture.sizes, fixture.running, fixture.state,
                                checkReady = { fixture.checks++; fixture.check() },
                                startDownload = { fixture.starts++ },
                                cancelDownload = { fixture.cancels++ },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun text(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Application>().getString(id, *args)
    private fun status(id: Int, vararg args: Any) = compose.onNodeWithText(text(id, *args)).performScrollTo().assertIsDisplayed()
    private fun download() = compose.onNodeWithText(text(R.string.settings_streaming_models_download)).performScrollTo().assertIsDisplayed()
    private fun cancel() = compose.onNodeWithText(text(R.string.settings_streaming_models_cancel))
    private fun openConfirmation() = download().assertIsEnabled().performClick()
    private fun visibleButton(tag: String) = compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().also {
        val bounds = it.getUnclippedBoundsInRoot()
        assertTrue(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp, "Touch target: $bounds")
    }

    private class Fixture(val sizes: ZipformerSileroSizes? = ZipformerSileroSizes(199_056_205, 2_327_524)) : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
        val running = MutableStateFlow(false)
        val state = MutableStateFlow<StreamingSpeechDownload>(StreamingSpeechDownload.Idle)
        val visible = mutableStateOf(true)
        var check: suspend () -> Boolean = { false }
        var checks = 0
        var starts = 0
        var cancels = 0
    }
}
