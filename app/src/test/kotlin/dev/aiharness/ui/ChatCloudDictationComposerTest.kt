package dev.aiharness.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.robolectric.shadows.ShadowDialog
import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.feature.chat.ChatCloudDictationSource
import dev.aiharness.feature.chat.ChatDictationBinding
import dev.aiharness.feature.chat.ChatDictationComposer
import dev.aiharness.feature.chat.ChatDictationSource
import dev.aiharness.feature.chat.RecordingDraftResult
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatCloudDictationComposerTest {
    private val compose = createRobolectricComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() { RuntimeEnvironment.setFontScale(2f) }
        override fun after() { RuntimeEnvironment.setFontScale(1f) }
    }).around(compose)

    @Test fun switchAndSelectionAreInertAndExactPositiveCreatesManualDraftOnly() {
        val f = render()
        tag("select-cloud").assertDoesNotExist()
        compose.runOnIdle { f.source.enabled.value = true }
        tag("select-cloud").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, f.source.begins) }
        tag("start-cloud").performScrollTo().performClick()
        val label = compose.onNodeWithText("HTTPS origin: https://voice.fixture.invalid", substring = true)
        label.performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Provider: Synthetic Voice", substring = true).assertExists()
        compose.onNodeWithText("Model: fixture-asr", substring = true).assertExists()
        compose.onNodeWithText("may incur provider charges", substring = true).assertExists()
        compose.onNodeWithText("manual draft only", substring = true).assertExists()
        compose.runOnIdle { assertEquals(0, f.source.starts) }
        dialog("confirm").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, f.source.starts)
            f.source.events.trySend(SpeechInputEvent.Final(0, "accepted text", SpeechInputRoute.CLOUD))
        }
        tag("add").assertDoesNotExist()
        tag("stop").performScrollTo().performClick()
        tag("add").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(f.writes.isEmpty())
            assertEquals(1, f.source.closes)
            f.source.events.trySend(SpeechInputEvent.Final(1, "late text", SpeechInputRoute.CLOUD))
        }
        compose.runOnIdle { f.revision.value = "current-draft-rev" }
        tag("add").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("accepted text" to "current-draft-rev"), f.writes) }
    }

    @Test fun oldDialogPositiveIsInertAfterDismissAndHostPauseOrSwitchOff() {
        val f = render()
        compose.runOnIdle { f.source.enabled.value = true }
        showDialog()
        val stale = dialog("confirm").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
        dialog("dismiss").performScrollTo().performClick()
        showDialog()
        compose.runOnIdle {
            stale()
            assertEquals(0, f.source.starts)
        }
        val current = dialog("confirm").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
        compose.runOnIdle {
            f.host.registry.currentState = Lifecycle.State.STARTED // Page can still report RESUMED.
            current()
            assertEquals(0, f.source.starts)
            f.host.registry.currentState = Lifecycle.State.RESUMED
        }
        showDialog()
        val disabled = dialog("confirm").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
        compose.runOnIdle {
            f.source.enabled.value = false
            disabled() // Before Compose has had a chance to remove the dialog.
            assertEquals(0, f.source.starts)
        }
        dialog("confirm").assertDoesNotExist()
        tag("select-cloud").assertDoesNotExist()
    }

    @Test fun disabledDuringCaptureReleasesItAndErasesCompletedText() {
        val f = render()
        compose.runOnIdle { f.source.enabled.value = true }
        showDialog()
        dialog("confirm").performScrollTo().performClick()
        compose.runOnIdle { f.source.events.trySend(SpeechInputEvent.Final(0, "never added", SpeechInputRoute.CLOUD)) }
        compose.runOnIdle { f.source.enabled.value = false }
        tag("select-cloud").assertDoesNotExist()
        tag("add").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, f.source.closes); assertTrue(f.writes.isEmpty()) }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h480dp-mdpi")
    fun chineseConsentExplainsFixedOperationAndBackCannotStart() {
        val f = render()
        compose.runOnIdle { f.source.operation = true; f.source.enabled.value = true }
        showDialog()
        compose.onNodeWithText("操作：fixture-asr", substring = true).assertExists()
        compose.onNodeWithText("HTTPS 源站：https://voice.fixture.invalid", substring = true).assertExists()
        compose.onNodeWithText("供应商可能收费", substring = true).assertExists()
        compose.onNodeWithText("仅供手动加入草稿", substring = true).assertExists()
        compose.onNodeWithText("同意并开始录音").performScrollTo().assertIsDisplayed()
        val oldPositive = dialog("confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        compose.runOnIdle { checkNotNull(ShadowDialog.getLatestDialog()).onBackPressed() }
        dialog("confirm").assertDoesNotExist()
        compose.runOnIdle { oldPositive(); assertEquals(0, f.source.starts) }
    }

    @Test fun leavingNavEntryDropsAcceptedTextAndRejectsLateResults() {
        val f = render()
        compose.runOnIdle { f.source.enabled.value = true }
        showDialog()
        dialog("confirm").performScrollTo().performClick()
        compose.runOnIdle { f.source.events.trySend(SpeechInputEvent.Final(0, "accepted but discarded", SpeechInputRoute.CLOUD)) }
        compose.runOnIdle {
            f.isCurrent = false
            f.page.registry.currentState = Lifecycle.State.STARTED
            f.source.events.trySend(SpeechInputEvent.Final(1, "late after leave", SpeechInputRoute.CLOUD))
            f.page.registry.currentState = Lifecycle.State.RESUMED
            f.isCurrent = true
        }
        tag("add").assertDoesNotExist()
        tag("select-cloud").assertExists()
        compose.runOnIdle { assertEquals(1, f.source.closes); assertTrue(f.writes.isEmpty()) }
    }

    private fun showDialog() {
        tag("select-cloud").performScrollTo().performClick()
        tag("start-cloud").performScrollTo().performClick()
        dialog("confirm").assertExists()
    }

    private fun tag(tag: String) = compose.onNodeWithTag("chat-dictation-$tag")
    private fun dialog(tag: String) = compose.onNodeWithTag("app-dialog-$tag")

    @Test fun persistedCloudDefaultStillRequiresConsentForEachAttempt() {
        val f = render(SpeechInputRoute.CLOUD)
        compose.runOnIdle { assertEquals(0, f.source.begins) }
        compose.runOnIdle { f.source.enabled.value = true }
        repeat(2) {
            tag("start-cloud").performScrollTo().performClick()
            dialog("confirm").assertExists()
            compose.runOnIdle { assertEquals(0, f.source.starts) }
            dialog("dismiss").performScrollTo().performClick()
        }
        compose.runOnIdle { assertEquals(2, f.source.begins) }
    }

    private fun render(defaultRoute: SpeechInputRoute = SpeechInputRoute.SYSTEM_ON_DEVICE): Fixture {
        val f = Fixture()
        val system = object : SpeechInputEngine { override fun start(): SpeechInputEngine.Capture = error("No fallback") }
        val source = ChatDictationSource(system, cloudSource = f.source) { error("No system mic") }
        compose.runOnIdle {
            f.host = Owner()
            f.page = Owner()
        }
        compose.setContent {
            val binding = ChatDictationBinding(source, { f.isCurrent }, f.host.lifecycle, defaultRoute) { text, rev, current, done ->
                assertTrue(current())
                f.writes += text to rev
                done(RecordingDraftResult.SAVED)
            }
            CompositionLocalProvider(LocalLifecycleOwner provides f.page) {
                AiHarnessTheme(mode = ThemeMode.LIGHT) { ChatDictationComposer("chat", binding, f.revision.value) }
            }
        }
        return f
    }

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this).also { it.currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    private class Fixture {
        lateinit var host: Owner
        lateinit var page: Owner
        var isCurrent = true
        val revision = mutableStateOf("draft-rev")
        val source = FakeSource()
        val writes = mutableListOf<Pair<String, String>>()
    }

    private class FakeSource : ChatCloudDictationSource {
        override val enabled = MutableStateFlow(false)
        var begins = 0
        var starts = 0
        var closes = 0
        var operation = false
        val events = Channel<SpeechInputEvent>(Channel.UNLIMITED)
        override fun begin(chatId: String, isCurrent: () -> Boolean): ChatCloudDictationSource.Attempt {
            assertEquals("chat", chatId)
            begins++
            return object : ChatCloudDictationSource.Attempt {
                val displayed = ChatCloudDictationSource.Proposal("Synthetic Voice", "fixture-asr", operation, "https://voice.fixture.invalid")
                override suspend fun propose() = displayed
                override fun confirm(proposal: ChatCloudDictationSource.Proposal) = flow {
                    assertTrue(proposal === displayed && isCurrent())
                    starts++
                    try { for (event in events) emit(event); awaitCancellation() }
                    finally { closes++ }
                }
                override fun revoke() = Unit
            }
        }
    }
}
