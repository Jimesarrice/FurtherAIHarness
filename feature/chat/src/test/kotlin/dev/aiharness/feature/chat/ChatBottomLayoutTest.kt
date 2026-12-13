package dev.aiharness.feature.chat

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.SpeechSynthesisService
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatBottomLayoutTest {
    @get:Rule val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val owner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }
    private lateinit var vm: ChatViewModel
    private lateinit var rootView: View

    @After fun clearViewModels() {
        if (::vm.isInitialized) vm.disposeRuntime()
        owner.viewModelStore.clear()
    }

    @Test fun shortConversationStaysAtTopWhenDeepyTogglesImeResizesAndMessagesAppend() {
        val reply = "A short reply."
        val nextQuestion = "A follow-up question."
        val nextReply = "A second short reply."
        val engine = ScriptedEngine(listOf(StreamChunk.TextDelta(0, nextReply), StreamChunk.Finish(FinishReason.STOP)))
        setChat(reply, engine)
        val composer = compose.onNodeWithTag("chat-composer")
        val transcript = compose.onNodeWithTag("chat-transcript")
        val questionNode = compose.onNodeWithText("Question")
        val replyNode = compose.onNodeWithText(reply)
        val pet = pet().assertIsDisplayed()
        val initialComposer = composer.getUnclippedBoundsInRoot()
        val initialTranscript = transcript.getUnclippedBoundsInRoot()
        val initialQuestion = questionNode.assertIsDisplayed().getUnclippedBoundsInRoot()
        val initialReply = replyNode.assertIsDisplayed().getUnclippedBoundsInRoot()
        val collapsed = pet.getUnclippedBoundsInRoot()
        val questionTopInset = initialQuestion.top - initialTranscript.top
        assertTrue(questionTopInset in Tokens.spaceLg..(Tokens.spaceLg + 16.dp), "First question top inset $questionTopInset")
        assertTrue(initialReply.top > initialQuestion.bottom)
        assertEquals(initialComposer.top - Tokens.minTouchTarget, collapsed.bottom)
        assertEquals(initialComposer.right, collapsed.right)

        fun assertShortConversationStaysInPlace() {
            assertEquals(initialQuestion, questionNode.assertIsDisplayed().getUnclippedBoundsInRoot())
            assertEquals(initialReply, replyNode.assertIsDisplayed().getUnclippedBoundsInRoot())
        }

        pet.performTouchInput { click() }
        compose.onNodeWithText(app.getString(CoreR.string.chat_pet_idle)).assertIsDisplayed()
        val expanded = pet.getUnclippedBoundsInRoot()
        assertEquals(collapsed.bottom, expanded.bottom)
        assertEquals(collapsed.right, expanded.right)
        assertTrue(expanded.top < collapsed.top)
        val regenerate = compose.onNodeWithContentDescription(app.getString(R.string.chat_regenerate))
            .assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(regenerate.bottom <= expanded.top)
        assertEquals(initialComposer, composer.getUnclippedBoundsInRoot())
        assertEquals(initialTranscript, transcript.getUnclippedBoundsInRoot())
        assertShortConversationStaysInPlace()

        applyIme(200)
        val withIme = composer.getUnclippedBoundsInRoot()
        assertTrue(withIme.top < initialComposer.top)
        assertEquals(withIme.top - initialComposer.top, pet.getUnclippedBoundsInRoot().bottom - expanded.bottom)
        assertShortConversationStaysInPlace()
        pet.performTouchInput { click() }
        compose.onNodeWithText(app.getString(CoreR.string.chat_pet_idle)).assertDoesNotExist()
        assertEquals(withIme, composer.getUnclippedBoundsInRoot())
        assertShortConversationStaysInPlace()
        applyIme(0)
        assertEquals(initialComposer, composer.getUnclippedBoundsInRoot())
        assertShortConversationStaysInPlace()

        compose.runOnIdle { assertTrue(vm.send(nextQuestion)) }
        compose.waitUntil(5_000) { vm.state.value.let { !it.running && it.messages.lastOrNull()?.content == nextReply } }
        val appendedQuestion = compose.onNodeWithText(nextQuestion).assertIsDisplayed().getUnclippedBoundsInRoot()
        val appendedReply = compose.onNodeWithText(nextReply).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(appendedQuestion.top > initialReply.bottom)
        assertTrue(appendedReply.top > appendedQuestion.bottom)
        assertShortConversationStaysInPlace()
    }

    @Test fun tallLastReplyScrollsAndBackToBottomIsClickableBesideExpandedDeepy() {
        val end = "End of the tall reply."
        val reply = (listOf("Start of the tall reply.") + List(60) { "Paragraph ${it + 1}." } + end)
            .joinToString("\n\n")
        setChat(reply)
        val composer = compose.onNodeWithTag("chat-composer")
        val transcript = compose.onNodeWithTag("chat-transcript")
        val back = compose.onNodeWithContentDescription(app.getString(R.string.chat_scroll_to_bottom))
        val lastParagraph = compose.onNodeWithText(end)
        lastParagraph.assertIsDisplayed()
        assertAtComposer()
        back.assertDoesNotExist()
        applyIme(200)
        lastParagraph.assertIsDisplayed()
        assertAtComposer()
        applyIme(0)
        lastParagraph.assertIsDisplayed()
        assertAtComposer()

        transcript.performTouchInput { swipeDown() }
        lastParagraph.assertIsNotDisplayed()
        val compactButton = back.assertIsDisplayed().getUnclippedBoundsInRoot()
        val pet = pet().assertIsDisplayed()
        assertTrue(compactButton.right < pet.getUnclippedBoundsInRoot().left)
        pet.performTouchInput { click() }
        compose.onNodeWithText(app.getString(CoreR.string.chat_pet_idle)).assertIsDisplayed()
        assertTrue(back.getUnclippedBoundsInRoot().right < pet.getUnclippedBoundsInRoot().left)
        assertEquals(transcript.getUnclippedBoundsInRoot().bottom, composer.getUnclippedBoundsInRoot().top)
        back.performTouchInput { click() }
        back.assertDoesNotExist()
        lastParagraph.assertIsDisplayed()
        assertAtComposer()
    }

    @Test fun homeDeepyTogglesWithoutMovingTheWelcomeOrInput() {
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    ChatHomeScreen(onStartChat = { _, _ -> }, creating = false, homeTouchGlowEnabled = false,
                        aboveComposer = { ToggleableDeepy() })
                }
            }
        }
        val welcome = compose.onNodeWithText(app.getString(R.string.home_welcome)).assertIsDisplayed()
        val input = compose.onNode(hasSetTextAction()).assertIsDisplayed()
        val initialWelcome = welcome.getUnclippedBoundsInRoot()
        val initialInput = input.getUnclippedBoundsInRoot()
        val pet = pet().assertIsDisplayed()
        val collapsed = pet.getUnclippedBoundsInRoot()
        assertTrue(collapsed.bottom < initialInput.top && collapsed.bottom > initialInput.top - 16.dp)
        pet.performTouchInput { click() }
        compose.onNodeWithText(app.getString(CoreR.string.chat_pet_idle)).assertIsDisplayed()
        assertEquals(collapsed.bottom, pet.getUnclippedBoundsInRoot().bottom)
        assertEquals(initialWelcome, welcome.getUnclippedBoundsInRoot())
        assertEquals(initialInput, input.getUnclippedBoundsInRoot())
    }

    private fun assertAtComposer() {
        val composerTop = compose.onNodeWithTag("chat-composer").getUnclippedBoundsInRoot().top
        val copyBottom = compose.onNodeWithContentDescription(app.getString(R.string.chat_copy))
            .assertIsDisplayed().getUnclippedBoundsInRoot().bottom
        assertTrue(copyBottom in (composerTop - 1.dp)..composerTop, "Last action bottom $copyBottom, composer top $composerTop")
    }

    private fun applyIme(bottom: Int) {
        compose.runOnIdle {
            val ime = WindowInsetsCompat.Type.ime()
            ViewCompat.dispatchApplyWindowInsets(rootView, WindowInsetsCompat.Builder()
                .setInsets(ime, Insets.of(0, 0, 0, bottom)).setVisible(ime, bottom > 0).build())
        }
    }

    private fun pet() = compose.onNodeWithContentDescription(
        app.getString(CoreR.string.chat_pet_description, app.getString(CoreR.string.chat_pet_idle)),
    )

    private fun setChat(reply: String, engine: CompletionEngine = CapturingEngine()) {
        val session = SessionEntity("bottom-layout", null, "Layout fixture", null, createdAt = 1, updatedAt = 1)
        val events = InMemoryEventStore().apply {
            append(session.id, SessionEvent.UserMessage("Question"))
            append(session.id, SessionEvent.AssistantStep(reply))
        }
        val tts = MessageTtsViewModel(app, object : SpeechSynthesisService {
            override suspend fun isAvailable() = false
            override suspend fun synthesize(text: String, voice: String?): ByteArray = error("No speech in layout tests")
        })
        ViewModelProvider(owner, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = tts as T
        })[MessageTtsViewModel::class.java]
        vm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to session.id)),
            FakeChatStore(listOf(session), emptyList(), emptyList()), FakeEngineFactory(engine),
            FakeLocalChatModelSource(listOf(LocalChatModel("layout.gguf", "Layout fixture")), engine),
            FakeDeepSeekChatTools(), FakeToolRegistryFactory(), events, Dispatchers.Unconfined,
        )
        compose.setContent {
            rootView = LocalView.current
            AiHarnessTheme {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalReducedMotion provides true) {
                    Box(Modifier.fillMaxSize()) {
                        ChatScreen(session.id, viewModel = vm, aboveComposer = { ToggleableDeepy() })
                    }
                }
            }
        }
        compose.waitUntil(5_000) { vm.state.value.historyLoaded && vm.state.value.models.isNotEmpty() }
    }

    @Composable
    private fun ToggleableDeepy() {
        var expanded by remember { mutableStateOf(false) }
        DeepyPet(DeepyStatus.IDLE, expanded, { expanded = !expanded })
    }
}
