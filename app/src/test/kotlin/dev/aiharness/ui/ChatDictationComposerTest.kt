package dev.aiharness.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.aiharness.core.data.settings.DictationRoutePreference
import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.feature.chat.ChatDictationBinding
import dev.aiharness.feature.chat.ChatDictationComposer
import dev.aiharness.feature.chat.ChatDictationSource
import dev.aiharness.feature.chat.ChatStreamingDictationSource
import dev.aiharness.feature.chat.ChatStreamingDictationSource.Event
import dev.aiharness.feature.chat.RecordingDraftResult
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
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
class ChatDictationComposerTest {
    private val compose = createRobolectricComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() { RuntimeEnvironment.setFontScale(2f) }
    }).around(compose)

    @Test fun narrowLargeTextShowsAccessibleStopReviewAndExplicitAdd() {
        val engine = FakeEngine()
        val added = mutableListOf<Pair<String, String>>()
        var revision by mutableStateOf<String?>(null)
        val binding = binding(engine) { text, rev, current, done ->
            assertTrue(current())
            added += text to rev
            done(if (added.size == 1) RecordingDraftResult.FAILED else RecordingDraftResult.SAVED)
        }
        compose.setContent { AiHarnessTheme(mode = ThemeMode.LIGHT) { ChatDictationComposer("s", binding, revision) } }
        compose.runOnIdle { assertTrue(engine.captures.isEmpty()) }
        action("start").assertIsDisplayed().performClick()
        val capture = lastCapture(engine)
        compose.onNodeWithText("System on-device · Short dictation").assertIsDisplayed()
        compose.runOnIdle { capture.emit(partial("synthetic partial")) }
        compose.onNodeWithText("synthetic partial").performScrollTo().assertIsDisplayed()
        action("add").assertDoesNotExist()
        action("stop").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("Microphone stopped. Waiting for the final transcript…").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, capture.stops)
            capture.emit(final("synthetic final"))
            capture.finish()
        }
        compose.onNodeWithText("synthetic partial").assertDoesNotExist()
        compose.onNodeWithText("synthetic final").performScrollTo().assertIsDisplayed()
        action("add").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { assertTrue(added.isEmpty()); revision = "r2" }
        action("add").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("Could not save dictation. The original chat draft was not overwritten. Retry or discard the result.")
            .performScrollTo().assertIsDisplayed()
        action("cancel").performScrollTo().assertIsDisplayed()
        action("add").performScrollTo().assertIsDisplayed().performClick()
        action("start").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("synthetic final" to "r2", "synthetic final" to "r2"), added) }
    }

    @Test fun holdReleaseStopsAndUpwardSwipeDiscardsWithoutAppending() {
        val engine = FakeEngine()
        val binding = binding(engine) { _, _, _, _ -> error("Hold must not append by itself") }
        compose.setContent { AiHarnessTheme(mode = ThemeMode.LIGHT) { ChatDictationComposer("s", binding, "r") } }
        action("hold").performTouchInput { longClick() }
        val released = lastCapture(engine)
        compose.runOnIdle {
            assertEquals(1, released.stops)
            released.emit(final("review me"))
            released.finish()
        }
        action("add").assertExists()
        action("cancel").performScrollTo().performClick()
        action("hold").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(700)
        val swiped = lastCapture(engine)
        action("hold").performTouchInput { moveTo(center - Offset(0f, 90f)); up() }
        compose.runOnIdle { assertEquals(1, swiped.cancels); assertEquals(0, swiped.stops) }
        action("add").assertDoesNotExist()
    }

    @Test fun backgroundAndSessionSwitchReleaseCaptureAndDropUnreviewedResults() {
        val engine = FakeEngine()
        val owner = TestOwner()
        var sessionId by mutableStateOf("first")
        val binding = binding(engine) { _, _, _, _ -> error("No explicit add for this test") }
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                AiHarnessTheme(mode = ThemeMode.LIGHT) { ChatDictationComposer(sessionId, binding, "rev") }
            }
        }
        action("start").performClick()
        val first = lastCapture(engine)
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitUntil { first.cancels == 1 }
        compose.runOnIdle {
            first.emit(final("late after background"))
            first.finish()
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        action("add").assertDoesNotExist()
        action("start").performClick()
        val second = lastCapture(engine)
        compose.runOnIdle { assertEquals(2, engine.captures.size); sessionId = "second" }
        // Drive composition first: waitUntil alone does not flush the Robolectric main looper.
        action("start").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, second.cancels)
            second.emit(final("late after switch"))
            second.finish()
        }
        action("add").assertDoesNotExist()
        action("start").assertIsDisplayed()
    }

    @Test fun narrowLargeTextRequiresANewQwenRecordingAfterSystemFailure() {
        val system = FakeEngine()
        val qwen = FakeEngine()
        val added = mutableListOf<String>()
        var revision by mutableStateOf("r1")
        var systemReservations = 0
        val binding = ChatDictationBinding(ChatDictationSource(system, qwen) { action ->
            systemReservations++
            action()
            true
        }, { true }) { text, rev, current, done ->
            assertTrue(current())
            assertEquals("r2", rev)
            added += text
            done(RecordingDraftResult.SAVED)
        }
        compose.setContent { AiHarnessTheme(mode = ThemeMode.LIGHT) { ChatDictationComposer("s", binding, revision) } }
        action("start").assertIsDisplayed().assertIsEnabled()
        action("select-qwen").performScrollTo().assertIsDisplayed().performClick()
        action("start-qwen").performScrollTo().assertIsDisplayed()
        action("cancel").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(system.captures.isEmpty()); assertTrue(qwen.captures.isEmpty()) }
        action("start").performScrollTo().performClick()
        val first = lastCapture(system)
        compose.runOnIdle { first.emit(SpeechInputEvent.Failed("unsupported_android_version")); first.close() }
        action("select-qwen").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { revision = "r2" }
        compose.onNodeWithText("Requires an installed Qwen3-ASR model. System dictation provides no reusable audio. Record a new clip, up to 10 seconds.")
            .performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertTrue(qwen.captures.isEmpty()); assertTrue(added.isEmpty()) }
        action("start-qwen").performScrollTo().assertIsDisplayed().performClick()
        val second = lastCapture(qwen)
        action("stop").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, second.stops)
            assertEquals(1, systemReservations)
            second.emit(SpeechInputEvent.Final(0, "fresh Qwen transcript", SpeechInputRoute.LOCAL_QWEN))
        }
        compose.onNodeWithText("fresh Qwen transcript").assertDoesNotExist()
        action("add").assertDoesNotExist()
        compose.runOnIdle { second.finish() }
        compose.onNodeWithText("fresh Qwen transcript").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertTrue(added.isEmpty()) }
        action("add").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("fresh Qwen transcript"), added) }
    }

    @Test fun qwenPreflightAndDecodeFailuresAreActionableAndNeverAddText() {
        val qwen = FakeEngine()
        val binding = ChatDictationBinding(ChatDictationSource(FakeEngine(), qwen) { error("system only") }, { true }) { _, _, _, _ ->
            error("Failed recognition cannot write a draft")
        }
        compose.setContent { AiHarnessTheme(mode = ThemeMode.LIGHT) { ChatDictationComposer("s", binding, "rev") } }
        val cases = mapOf(
            "asr_assets_not_ready" to "Qwen3-ASR is not ready.",
            "record_audio_permission_missing" to "Dictation needs microphone access.",
            "microphone_busy" to "The microphone or recognizer is busy",
            "decode_failed" to "On-device Qwen could not decode this recording.",
        )
        for ((code, message) in cases) {
            action("select-qwen").performScrollTo().performClick()
            action("start-qwen").performScrollTo().performClick()
            val capture = lastCapture(qwen)
            compose.runOnIdle { capture.emit(SpeechInputEvent.Failed(code)); capture.close() }
            compose.onNodeWithText(message, substring = true).performScrollTo().assertIsDisplayed()
            action("add").assertDoesNotExist()
            action("cancel").performScrollTo().assertIsDisplayed().performClick()
        }
        compose.runOnIdle { assertEquals(cases.size, qwen.captures.size) }
    }

    @Test fun narrowLargeTextStreamingSelectionIsInertAndOnlyCompleteBatchCanBeAddedOnce() {
        val system = FakeEngine()
        val qwen = FakeEngine()
        val streamingEvents = Channel<Event>(Channel.UNLIMITED)
        var starts = 0
        var revision by mutableStateOf("initial")
        val writes = mutableListOf<Pair<String, String>>()
        val streaming = ChatStreamingDictationSource { allowed ->
            assertTrue(allowed())
            starts++
            object : ChatStreamingDictationSource.Capture {
                override val events = streamingEvents.receiveAsFlow()
                override suspend fun stop() = Unit
                override suspend fun cancel() = Unit
            }
        }
        val binding = ChatDictationBinding(ChatDictationSource(system, qwen, streaming) { error("No system fallback") }, { true }) { text, rev, current, done ->
            assertTrue(current())
            writes += text to rev
            done(RecordingDraftResult.SAVED)
        }
        compose.setContent { AiHarnessTheme(mode = ThemeMode.LIGHT) { ChatDictationComposer("s", binding, revision) } }
        action("select-streaming").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { revision = "updated" }
        compose.onNodeWithText("Local streaming preview + sentence-by-sentence Qwen finalization")
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("not to Qwen finalization", substring = true).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, starts) }
        action("start-streaming").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, starts)
            check(streamingEvents.trySend(Event.SessionDraft("synthetic preview")).isSuccess)
        }
        compose.onNodeWithText("synthetic preview").performScrollTo().assertIsDisplayed()
        action("add").assertDoesNotExist()
        compose.runOnIdle {
            check(streamingEvents.trySend(Event.Completed(listOf(
                SpeechInputEvent.Final(0, "first sentence", SpeechInputRoute.LOCAL_QWEN),
                SpeechInputEvent.Final(1, "second sentence", SpeechInputRoute.LOCAL_QWEN),
            ))).isSuccess)
        }
        action("add").assertDoesNotExist()
        compose.runOnIdle { streamingEvents.close() }
        compose.onNodeWithText("synthetic preview").assertDoesNotExist()
        compose.onNodeWithText("first sentence\nsecond sentence").performScrollTo().assertIsDisplayed()
        action("add").performScrollTo().assertIsDisplayed().performClick()
        action("add").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("first sentence\nsecond sentence" to "updated"), writes)
            assertTrue(system.captures.isEmpty() && qwen.captures.isEmpty())
        }
    }

    @Test fun senseVoiceDefaultIsInertAndCanBeTemporarilySwitched() {
        val system = FakeEngine()
        val senseVoice = FakeEngine()
        val binding = ChatDictationBinding(
            source = ChatDictationSource(system, senseVoiceEngine = senseVoice) { error("No system fallback") },
            isCurrentPage = { true },
            hostLifecycle = null,
            defaultRoute = checkNotNull(DictationRoutePreference.fromWireKey("sensevoice").route),
        ) { _, _, _, _ -> error("No explicit add for this test") }
        compose.setContent { AiHarnessTheme(mode = ThemeMode.LIGHT) { ChatDictationComposer("s", binding, "rev") } }
        action("start-sensevoice").performScrollTo().assertIsDisplayed()
        action("hold").assertDoesNotExist()
        action("select-system").performScrollTo().performClick()
        action("start").assertExists()
        action("select-sensevoice").performScrollTo().performClick()
        action("start-sensevoice").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertTrue(senseVoice.captures.isEmpty()); assertTrue(system.captures.isEmpty()) }

        action("start-sensevoice").performClick()
        val capture = lastCapture(senseVoice)
        compose.onNodeWithText("SenseVoice Fast").performScrollTo().assertIsDisplayed()
        action("add").assertDoesNotExist()
        action("stop").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, capture.stops)
            capture.emit(SpeechInputEvent.Final(0, "fast transcript", SpeechInputRoute.LOCAL_SENSEVOICE))
            capture.finish()
        }
        compose.onNodeWithText("fast transcript").performScrollTo().assertIsDisplayed()
        action("cancel").performScrollTo().performClick()
        action("start-sensevoice").performScrollTo().assertIsDisplayed().performClick()

        val unavailable = lastCapture(senseVoice)
        compose.runOnIdle {
            unavailable.emit(SpeechInputEvent.Failed("sensevoice_assets_not_ready"))
            unavailable.close()
        }
        compose.onNodeWithText("Install or redownload SenseVoice-Small and Silero VAD in Model downloads.")
            .performScrollTo().assertIsDisplayed()
        action("add").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, senseVoice.captures.size); assertTrue(system.captures.isEmpty()) }
    }

    private fun action(name: String) = compose.onNodeWithTag("chat-dictation-$name")
    private fun lastCapture(engine: FakeEngine): FakeCapture {
        compose.waitForIdle()
        return engine.captures.last()
    }

    private fun binding(
        engine: FakeEngine,
        append: (String, String, () -> Boolean, (RecordingDraftResult) -> Unit) -> Unit,
    ) = ChatDictationBinding(ChatDictationSource(engine) { action -> action(); true }, { true }, append)

    private fun partial(text: String) = SpeechInputEvent.Partial(0, text, SpeechInputRoute.SYSTEM_ON_DEVICE)
    private fun final(text: String) = SpeechInputEvent.Final(0, text, SpeechInputRoute.SYSTEM_ON_DEVICE)

    private class TestOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private class FakeEngine : SpeechInputEngine {
        val captures = mutableListOf<FakeCapture>()
        override fun start() = FakeCapture().also { captures += it }
    }

    private class FakeCapture : SpeechInputEngine.Capture {
        private val channel = Channel<SpeechInputEvent>(Channel.UNLIMITED)
        override val events = channel.receiveAsFlow()
        var stops = 0
        @Volatile var cancels = 0
        fun emit(event: SpeechInputEvent) { check(channel.trySend(event).isSuccess) }
        fun close() { channel.close() }
        fun finish() { emit(SpeechInputEvent.Completed); close() }
        override suspend fun stop() { stops++ }
        override suspend fun cancel() { cancels++ }
    }
}
