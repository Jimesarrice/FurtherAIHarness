package dev.aiharness.feature.chat

import androidx.lifecycle.SavedStateHandle
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.engine.*
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.PendingInput
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.session.SessionInbox
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BoundedInboxViewModelTest {
    @Test fun `explicit direct send releases its reservation after a load error`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val session = SessionEntity(id = "bounded-queue", assistantId = null, title = "Fixture", modelRef = null,
                createdAt = 1, updatedAt = 1)
            val chatStore = FakeChatStore(listOf(session), emptyList(), emptyList(), AppSettings())
            val events = InMemoryEventStore()
            val input = PendingInput("direct", "short question")
            events.append(session.id, SessionEvent.InboxPut(input))
            val allowLoadError = CompletableDeferred<Unit>()
            var requests = 0
            val engine = object : CompletionEngine, TextOnlyEngine {
                override val id = "bounded-fixture"
                override fun stream(request: GenerateRequest) = flow {
                    assertEquals(2048, request.contextLimit)
                    assertTrue(request.sampling.maxTokens > 0)
                    assertEquals(input.text, request.messages.last().content)
                    if (++requests == 1) {
                        allowLoadError.await()
                        emit(StreamChunk.Error(LlmFailure(LlmErrorCode.MODEL_LOAD, "fixture load failed")))
                        emit(StreamChunk.Finish(FinishReason.ERROR))
                    } else {
                        emit(StreamChunk.TextDelta(0, "answer"))
                        emit(StreamChunk.Finish(FinishReason.STOP))
                    }
                }
                override suspend fun stop() = Unit
            }
            val source = object : LocalChatModelSource {
                override fun observeModels() = flowOf(listOf(LocalChatModel("fixture.gguf", "Fixture")))
                override fun boundedTextContext(fileName: String) = 2048
                override fun createEngine(fileName: String, contextLimit: Int) = engine
            }
            val vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to session.id)), chatStore,
                FakeEngineFactory(engine), source, FakeDeepSeekChatTools(), FakeToolRegistryFactory(), events, dispatcher)
            advanceUntilIdle()
            assertTrue(vm.state.value.queuePaused)
            vm.steerPending(input.id)
            runCurrent()
            assertEquals(1, requests)
            vm.withdrawPending(input.id)
            runCurrent()
            assertEquals(listOf(input.id), SessionInbox.derive(events.events(session.id)).map { it.id })
            allowLoadError.complete(Unit)
            advanceUntilIdle()
            assertEquals(1, requests)
            assertEquals(listOf(input.id), vm.state.value.pendingInputs.map { it.id })
            vm.steerPending(input.id)
            advanceUntilIdle()
            assertEquals(2, requests)
            assertTrue(vm.state.value.pendingInputs.isEmpty())
            assertEquals(input.id, events.events(session.id).map { it.event }.filterIsInstance<SessionEvent.UserMessage>().single().inboxId)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
