package dev.aiharness.agent

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.MessageProjection
import dev.aiharness.core.session.SessionEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * AgentLoop 事件落库集成（core-session）：每轮 append-only 落库 + deriveMessages 投影重建 + 向后兼容。
 */
class AgentLoopEventLogTest {

    private class FakeEngine(private val responses: List<List<StreamChunk>>) : CompletionEngine {
        override val id = "fake"
        private var count = 0
        override fun stream(request: GenerateRequest): Flow<StreamChunk> {
            val idx = count.coerceAtMost(responses.size - 1)
            count++
            return responses[idx].asFlow()
        }
        override suspend fun stop() {}
    }

    private fun toolCall(id: String, name: String, args: String): List<StreamChunk> = listOf(
        StreamChunk.BlockStart(0, BlockType.TOOL_CALL),
        StreamChunk.BlockEnd(0, ContentBlock.ToolCall(id, name, args)),
        StreamChunk.Finish(FinishReason.TOOL_CALLS),
    )

    private fun text(t: String): List<StreamChunk> = listOf(
        StreamChunk.BlockStart(0, BlockType.TEXT),
        StreamChunk.TextDelta(0, t),
        StreamChunk.BlockEnd(0, ContentBlock.Text(t)),
        StreamChunk.Finish(FinishReason.STOP),
    )

    private fun req() = GenerateRequest(model = "m", messages = listOf(ChatMessage(Role.USER, "算 23*45")))
    private fun calcRegistry() = ToolRegistry(listOf(CalculateTool.definition))

    @Test
    fun eventsLoggedForToolLoop() = runTest {
        val store = InMemoryEventStore()
        val engine = FakeEngine(listOf(toolCall("c1", "calculate", """{"expression":"23*45"}"""), text("1035")))
        AgentLoop(engine, calcRegistry(), eventStore = store, sessionId = "s").run(req()).toList()

        val events = store.events("s").map { it.event }
        assertTrue(events.first() is SessionEvent.TurnStart, "首事件应 TurnStart")
        assertTrue(events.any { it is SessionEvent.UserMessage && it.content == "算 23*45" })
        assertTrue(events.any { it is SessionEvent.AssistantStep && it.toolCalls.any { c -> c.id == "c1" } })
        assertTrue(events.any { it is SessionEvent.ToolResult && it.callId == "c1" && it.content == "1035" })
        assertTrue(events.last() is SessionEvent.TurnEnd, "末事件应 TurnEnd")
    }

    @Test
    fun projectionReconstructsConversation() = runTest {
        val store = InMemoryEventStore()
        val engine = FakeEngine(listOf(toolCall("c1", "calculate", """{"expression":"23*45"}"""), text("1035")))
        AgentLoop(engine, calcRegistry(), eventStore = store, sessionId = "s").run(req()).toList()

        val msgs = MessageProjection.deriveMessages(store.events("s"))
        assertTrue(msgs.any { it.role == Role.USER && it.content == "算 23*45" })
        assertTrue(msgs.any { it.role == Role.TOOL && it.toolCallId == "c1" && it.content == "1035" })
        assertTrue(msgs.any { it.role == Role.ASSISTANT && it.content == "1035" })
    }

    @Test
    fun reasoningPersistedAndProjected() = runTest {
        val store = InMemoryEventStore()
        val engine = FakeEngine(
            listOf(
                listOf(
                    StreamChunk.BlockStart(0, BlockType.TEXT),
                    StreamChunk.ReasoningDelta(0, "先想"),
                    StreamChunk.ReasoningDelta(0, "一下"),
                    StreamChunk.TextDelta(0, "答案"),
                    StreamChunk.BlockEnd(0, ContentBlock.Text("答案")),
                    StreamChunk.Finish(FinishReason.STOP),
                )
            )
        )
        AgentLoop(engine, calcRegistry(), eventStore = store, sessionId = "s").run(req()).toList()
        val step = store.events("s").map { it.event }
            .filterIsInstance<SessionEvent.AssistantStep>()
            .last()
        assertEquals("先想一下", step.reasoning)
        val msgs = MessageProjection.deriveMessages(store.events("s"))
        assertEquals("先想一下", msgs.last().reasoning)
    }

    @Test
    fun userImagePathsPersistedAndProjected() = runTest {
        val store = InMemoryEventStore()
        val engine = FakeEngine(listOf(text("收到")))
        val request = GenerateRequest(
            model = "m",
            messages = listOf(ChatMessage(Role.USER, "看图", imagePaths = listOf("/tmp/a.png", "/tmp/b.svg"))),
        )
        AgentLoop(engine, calcRegistry(), eventStore = store, sessionId = "s").run(request).toList()
        val user = store.events("s").map { it.event }.filterIsInstance<SessionEvent.UserMessage>().single()
        assertEquals(listOf("/tmp/a.png", "/tmp/b.svg"), user.imagePaths)
        val projected = MessageProjection.deriveMessages(store.events("s")).first { it.role == Role.USER }
        assertEquals(listOf("/tmp/a.png", "/tmp/b.svg"), projected.imagePaths)
    }

    @Test
    fun noEventStoreBackwardCompatible() = runTest {
        // 默认 eventStore=null → 循环正常、不落库（向后兼容）
        val engine = FakeEngine(listOf(text("直接回答")))
        val events = AgentLoop(engine, calcRegistry()).run(req()).toList()
        assertTrue(events.any { it is AgentEvent.Completed })
    }

    @Test
    fun seqMonotonicInLog() = runTest {
        val store = InMemoryEventStore()
        val engine = FakeEngine(listOf(toolCall("c1", "calculate", """{"expression":"1+1"}"""), text("2")))
        AgentLoop(engine, calcRegistry(), eventStore = store, sessionId = "s").run(req()).toList()
        val seqs = store.events("s").map { it.seq }
        assertEquals(seqs.sorted(), seqs, "seq 应单调递增")
        assertTrue(seqs.size >= 5, "至少 TurnStart/User/AssistantStep/ToolResult/AssistantStep/TurnEnd")
    }
    @Test
    fun cancellingBeforeFirstTokenClosesTurnAndAllowsAnotherRequest() = runTest {
        val store = InMemoryEventStore()
        val started = CompletableDeferred<Unit>()
        var attempts = 0
        val engine = object : CompletionEngine {
            override val id = "waiting-for-model"
            override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow {
                if (++attempts == 1) {
                    started.complete(Unit)
                    awaitCancellation()
                }
                for (chunk in text("Earth.")) emit(chunk)
            }
            override suspend fun stop() = Unit
        }
        val loop = AgentLoop(engine, ToolRegistry(), eventStore = store, sessionId = "s")
        val running = launch { loop.run(req()).collect {} }
        started.await()
        running.cancelAndJoin()

        val events = store.events("s").map { it.event }
        val cancelled = events.filterIsInstance<SessionEvent.TurnEnd>().single()
        val measurement = events.filterIsInstance<SessionEvent.InferenceMeasured>().single().metrics
        assertEquals("CANCELLED", cancelled.reason)
        assertEquals(cancelled.turnId, measurement.turnId)
        assertTrue(measurement.failed)
        assertEquals(null, measurement.firstTokenMs)
        assertTrue(events.none { it is SessionEvent.AssistantStep })

        val next = loop.run(req()).toList()
        assertEquals(FinishReason.STOP, next.filterIsInstance<AgentEvent.Completed>().single().finishReason)
        assertEquals("Earth.", MessageProjection.deriveMessages(store.events("s")).last().content)
    }

    @Test
    fun cancelledStreamKeepsPartialAnswerAndClosesTurn() = runTest {
        val store = InMemoryEventStore()
        val engine = object : CompletionEngine {
            override val id = "cancelled"
            override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow {
                emit(StreamChunk.TextDelta(0, "partial answer"))
                throw CancellationException("stopped")
            }
            override suspend fun stop() = Unit
        }
        try { AgentLoop(engine, ToolRegistry(), eventStore = store, sessionId = "s").run(req()).toList() }
        catch (_: CancellationException) { }
        assertEquals("partial answer", MessageProjection.deriveMessages(store.events("s")).last().content)
        assertEquals("CANCELLED", (store.events("s").last().event as SessionEvent.TurnEnd).reason)
    }

}