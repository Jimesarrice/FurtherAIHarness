package dev.aiharness.agent

import dev.aiharness.core.engine.*
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.PendingInput
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.session.SessionInbox
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.*

class BoundedTextTurnTest {
    private val store = InMemoryEventStore()
    private val budget = BoundedTextBudget(2048)
    private val system = ChatMessage(Role.SYSTEM, "base")
    private fun user(text: String) = ChatMessage(Role.USER, text)
    private fun assistant(text: String) = ChatMessage(Role.ASSISTANT, text)
    private fun request(vararg messages: ChatMessage) = GenerateRequest("qwen4", listOf(system) + messages)
    private fun pending(id: String, text: String): SessionEvent.UserMessage {
        store.append("session", SessionEvent.InboxPut(PendingInput(id, text, nextStep = true)))
        return SessionEvent.UserMessage(text, inboxId = id)
    }
    private fun log() = store.events("session").map { it.event }
    private fun pendingIds() = SessionInbox.derive(store.events("session")).map { it.id }
    private fun reply(text: String) = listOf(StreamChunk.TextDelta(0, text), StreamChunk.Finish(FinishReason.STOP))
    private fun engine(chunks: (GenerateRequest) -> List<StreamChunk>) = object : CompletionEngine {
        override val id = "fake-qwen4"
        override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow { chunks(request).forEach { emit(it) } }
        override suspend fun stop() = Unit
    }

    @Test fun `steering at both boundaries refits original history and consumes before each assistant`() = runTest {
        val early = pending("early", "早".repeat(120))
        val late = pending("late", "后续")
        val oldUser = user("old question")
        val oldAnswer = assistant("a".repeat(1060))
        val newest = user("本轮")
        var attempts = 0
        val captured = engine { req ->
            assertEquals(512, req.sampling.maxTokens)
            assertEquals(2048, req.contextLimit)
            when (++attempts) {
                1 -> {
                    assertEquals(listOf(system, newest, user(early.content)), req.messages)
                    assertEquals(listOf("early", "late"), pendingIds())
                    reply("answer 1")
                }
                2 -> {
                    assertEquals(listOf(system, newest, user(early.content), assistant("answer 1"), user(late.content)), req.messages)
                    assertEquals(listOf("late"), pendingIds())
                    reply("answer 2")
                }
                else -> error("extra attempt")
            }
        }
        var claims = 0
        AgentLoop(captured, ToolRegistry(), eventStore = store, onDevice = true)
            .run(request(oldUser, oldAnswer, newest), boundedText = BoundedTextTurn(budget) {
                when (++claims) { 1 -> listOf(early); 2 -> listOf(late); else -> emptyList() }
            }).toList()
        assertEquals(2, attempts)
        assertEquals(listOf("本轮", early.content, "answer 1", late.content, "answer 2"), log().mapNotNull {
            when (it) { is SessionEvent.UserMessage -> it.content; is SessionEvent.AssistantStep -> it.text; else -> null }
        })
        assertTrue(pendingIds().isEmpty())
    }

    @Test fun `budget rejection leaves the direct and steered inputs intact without starting the engine`() = runTest {
        val first = pending("direct", "short")
        val extra = pending("steered", "太".repeat(500))
        val loop = AgentLoop(engine { error("budget rejection must not enter stream") }, ToolRegistry(), eventStore = store, onDevice = true)
        assertFailsWith<IllegalArgumentException> {
            loop.run(request(user(first.content)), inboxId = first.inboxId,
                boundedText = BoundedTextTurn(budget) { listOf(extra) }).toList()
        }
        assertEquals(listOf("direct", "steered"), pendingIds())
        assertTrue(log().none { it is SessionEvent.UserMessage || it is SessionEvent.AssistantStep })
    }

    @Test fun `load errors and empty completions leave direct input pending`() = runTest {
        val first = pending("direct", "ask")
        val failed = listOf(StreamChunk.Error(LlmFailure(LlmErrorCode.MODEL_LOAD, "fixture load failed")), StreamChunk.Finish(FinishReason.ERROR))
        val empty = listOf(StreamChunk.BlockStart(0, BlockType.TEXT), StreamChunk.TextDelta(0, " "),
            StreamChunk.BlockEnd(0, ContentBlock.Text(" ")), StreamChunk.Finish(FinishReason.STOP))
        for (chunks in listOf(failed, empty)) {
            val events = AgentLoop(engine { assertEquals(listOf("direct"), pendingIds()); chunks }, ToolRegistry(),
                eventStore = store, onDevice = true)
                .run(request(user(first.content)), inboxId = first.inboxId, boundedText = BoundedTextTurn(budget)).toList()
            assertEquals(FinishReason.ERROR, events.filterIsInstance<AgentEvent.Completed>().single().finishReason)
            assertTrue(events.none { it == AgentEvent.BoundedInboxCommitted })
            assertEquals(listOf("direct"), pendingIds())
            assertTrue(log().none { it is SessionEvent.UserMessage || it is SessionEvent.AssistantStep })
        }
    }

    @Test fun `direct input commits on output once even if the response must retry`() = runTest {
        val first = pending("direct", "ask")
        var attempts = 0
        val captured = engine { req ->
            assertEquals(listOf(system, user(first.content)), req.messages)
            if (++attempts == 1) {
                assertEquals(listOf("direct"), pendingIds())
                listOf(StreamChunk.TextDelta(0, "partial"), StreamChunk.Error(LlmFailure(LlmErrorCode.NETWORK, "retry", retryable = true)))
            } else {
                assertTrue(pendingIds().isEmpty())
                reply("answer")
            }
        }
        val events = AgentLoop(captured, ToolRegistry(), eventStore = store, onDevice = true)
            .run(request(user(first.content)), inboxId = first.inboxId, boundedText = BoundedTextTurn(budget)).toList()
        assertEquals(2, attempts)
        assertEquals(1, events.count { it == AgentEvent.BoundedInboxCommitted })
        assertEquals(first, log().filterIsInstance<SessionEvent.UserMessage>().single())
        assertEquals("answer", log().filterIsInstance<SessionEvent.AssistantStep>().single().text)
        assertTrue(log().indexOf(first) < log().indexOfFirst { it is SessionEvent.AssistantStep })
    }

    @Test fun `meeting reference uses UTF8 slack only and never tags a skipped reference`() = runTest {
        val meeting = "会议引用\n<meeting_transcript>\n" + "会😀".repeat(900) + "\n</meeting_transcript>"
        val short = user("结论？")
        val long = user("x".repeat(1360))
        for (query in listOf(short, long)) {
            val response = AgentLoop(engine { req ->
                assertEquals(query, req.messages.last())
                val fitted = req.messages.first()
                assertEquals(512, budget.outputLimit(req.messages, 0))
                if (query == short) {
                    assertTrue(fitted.content.contains("会😀"))
                    assertTrue(fitted.content.endsWith("</meeting_transcript>"))
                    assertEquals(fitted.content, fitted.content.encodeToByteArray().decodeToString(throwOnInvalidSequence = true))
                    assertEquals(setOf(LocalContentSource.RECORDING), fitted.localSources)
                } else assertEquals(system, fitted)
                reply("答")
            }, ToolRegistry(), eventStore = store, onDevice = true)
                .run(request(query), boundedText = BoundedTextTurn(budget, meeting)).toList()
            val expected = if (query == short) setOf(LocalContentSource.RECORDING) else emptySet()
            assertEquals(expected, response.filterIsInstance<AgentEvent.ModelChunk>().first().localSources)
            assertEquals(expected, log().filterIsInstance<SessionEvent.AssistantStep>().last().localSources)
        }
    }

    @Test fun `tool only output commits queued input and returns the approved result to the model`() = runTest {
        val first = pending("direct", "run the tool")
        val schema = ToolSchema("fixture", "returns a local result", "{}")
        val call = ContentBlock.ToolCall("call-1", schema.name, "{}")
        var executions = 0
        var approvals = 0
        val result = "只有宿主知道的结果🚀".repeat(200)
        val tool = ToolDefinition(schema, isReadOnly = true, executor = ToolExecutor {
            assertTrue(pendingIds().isEmpty())
            assertEquals(1, approvals)
            executions++
            ToolResult(result)
        }, requiresConfirmation = true)
        var attempts = 0
        val captured = engine { req ->
            assertEquals(listOf(schema), req.tools)
            assertEquals(2048, req.contextLimit)
            if (++attempts == 1) {
                assertEquals(listOf("direct"), pendingIds())
                listOf(StreamChunk.BlockEnd(1, call), StreamChunk.Finish(FinishReason.TOOL_CALLS))
            } else {
                assertEquals(1, executions)
                assertEquals(call.id, req.messages.last().toolCallId)
                val receipt = req.messages.last().content
                assertTrue(receipt.endsWith("[工具结果已截短，完整内容见工具回执]"))
                assertTrue(result.startsWith(receipt.substringBefore('\n')))
                assertEquals(receipt, receipt.encodeToByteArray().decodeToString(throwOnInvalidSequence = true))
                assertEquals(call.id, req.messages[req.messages.lastIndex - 1].toolCalls.single().id)
                reply("used the tool result")
            }
        }
        val events = AgentLoop(captured, ToolRegistry(listOf(tool)),
            approval = ApprovalGate(Approver { id, name, _ ->
                assertEquals(call.id, id)
                assertEquals(schema.name, name)
                approvals++
                true
            }), eventStore = store, onDevice = true)
            .run(request(user(first.content)).copy(tools = listOf(schema)), inboxId = first.inboxId,
                boundedText = BoundedTextTurn(budget, allowTools = true)).toList()
        assertEquals(2, attempts)
        assertEquals(1, executions)
        assertEquals(1, events.count { it == AgentEvent.BoundedInboxCommitted })
        assertEquals(result, log().filterIsInstance<SessionEvent.ToolResult>().single().content)
        assertEquals("used the tool result", log().filterIsInstance<SessionEvent.AssistantStep>().last().text)
    }

    @Test fun `native tool selection makes a deferred tool visible without bypassing approval`() = runTest {
        val deferred = (1..8).map { index ->
            ToolDefinition(ToolSchema("fixture_$index", "fixture description ".repeat(30), "{}"),
                isReadOnly = false, executor = ToolExecutor { error("A denied tool must not execute") })
        }
        val schema = deferred.first().schema
        val taskList = TaskListTool.definition
        val advertised = deferred.map { it.schema } + taskList.schema
        val select = NativeToolSelection.schema
        fun call(id: String, name: String, arguments: String) = listOf(
            StreamChunk.BlockEnd(1, ContentBlock.ToolCall(id, name, arguments)), StreamChunk.Finish(FinishReason.TOOL_CALLS),
        )
        var attempts = 0
        val captured = engine { req ->
            when (++attempts) {
                1 -> {
                    assertEquals(setOf(select, taskList.schema), req.tools.toSet())
                    assertTrue(req.messages.first().content.contains(schema.name))
                    call("bad", select.name, """{"names":["not_registered"]}""")
                }
                2 -> {
                    assertTrue(req.messages.last().toolResultIsError)
                    assertFalse(schema in req.tools)
                    call("select", select.name, """{"names":["${schema.name}"]}""")
                }
                3 -> {
                    assertFalse(req.messages.last().toolResultIsError, req.messages.last().content)
                    assertEquals(setOf(select, taskList.schema, schema), req.tools.toSet())
                    call("write", schema.name, "{}")
                }
                4 -> {
                    assertTrue(req.messages.last().toolResultIsError)
                    reply("denied")
                }
                else -> error("Unexpected request")
            }
        }
        val native = object : CompletionEngine by captured {
            override val usesNativeToolTemplate = true
        }
        val approvals = mutableListOf<String>()
        AgentLoop(native, ToolRegistry(deferred + taskList), ApprovalGate(Approver { _, name, _ ->
            approvals.add(name)
            false
        }), eventStore = store, onDevice = true, taskListEnabled = true)
            .run(request(user("Use the fixture tool")).copy(tools = advertised),
                boundedText = BoundedTextTurn(BoundedTextBudget(8192), allowTools = true)).toList()
        assertEquals(4, attempts)
        assertEquals(listOf(schema.name), approvals)
        assertEquals(listOf(true, false, true), log().filterIsInstance<SessionEvent.ToolResult>().map { it.isError })
    }

    @Test fun `unbounded direct and steering still consume before stream even on load error`() = runTest {
        val first = pending("direct", "old direct")
        val extra = pending("steered", "old steering")
        AgentLoop(engine { req ->
            assertTrue(pendingIds().isEmpty())
            assertEquals(listOf(system, user(first.content), user(extra.content)), req.messages)
            assertEquals(0, req.sampling.maxTokens)
            listOf(StreamChunk.Error(LlmFailure(LlmErrorCode.MODEL_LOAD, "load failed")), StreamChunk.Finish(FinishReason.ERROR))
        }, ToolRegistry(), eventStore = store, onDevice = true, claimSteering = {
            store.append("session", extra)
            listOf(user(extra.content))
        }).run(request(user(first.content)), inboxId = first.inboxId).toList()
        assertEquals(listOf(first, extra), log().filterIsInstance<SessionEvent.UserMessage>())
    }
}
