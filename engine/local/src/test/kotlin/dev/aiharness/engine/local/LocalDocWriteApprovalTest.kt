package dev.aiharness.engine.local

import dev.aiharness.agent.AgentEvent
import dev.aiharness.agent.AgentLoop
import dev.aiharness.agent.ApprovalGate
import dev.aiharness.agent.ApprovalMode
import dev.aiharness.agent.Approver
import dev.aiharness.agent.ToolRegistry
import dev.aiharness.agent.workspace.DocWriteTool
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.workspace.InMemoryWorkspaceStore
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LocalDocWriteApprovalTest {
    private val title = "QA214"
    private val content = "# Synthetic\n\n> \"quoted\" <think>literal</think>\nPath: C:\\QA\\draft.md\n"
    private val args = """{"title":"QA214","content":"# Synthetic\n\n> \"quoted\" <think>literal</think>\nPath: C:\\QA\\draft.md\n"}"""
    private val wire = """<tool_call>{"name":"doc_write","arguments":${args.replace("<", "\\u003c").replace(">", "\\u003e")}}</tool_call>"""

    @Test fun `escaped doc write waits for manual approval and writes exact text once`() = runBlocking {
        verifyEscapedCall(allow = true)
    }

    @Test fun `escaped doc write denied by manual approval never writes`() = runBlocking {
        verifyEscapedCall(allow = false)
    }

    @Test fun `thought end and apparent opener do not dispatch an interrupted doc write`() = runBlocking {
        val opening = """<tool_call>{"name":"doc_write","arguments":{"title":"QA214","content":"Partial"""
        for (tail in listOf("", "\"}}</tool_call>", wire)) {
            val store = InMemoryWorkspaceStore()
            val harness = runFixture("$opening<think>reflecting</think>$tail", store) { _, _, _ ->
                error("Interrupted capture reached approval")
            }
            assertTrue(harness.none { it is AgentEvent.ToolExecuted })
            assertTrue(harness.filterIsInstance<AgentEvent.ModelChunk>().none { it.chunk is StreamChunk.ToolCallDelta })
            assertTrue(store.listDocs().isEmpty())
        }
    }

    private suspend fun verifyEscapedCall(allow: Boolean) {
        val store = InMemoryWorkspaceStore()
        val approvals = mutableListOf<String>()
        val events = runFixture(wire, store) { id, name, preview ->
            assertEquals("doc_write", name)
            assertEquals("L1\n$args", preview)
            assertTrue(store.listDocs().isEmpty(), "No write before approval")
            approvals += id
            allow
        }
        val delta = events.filterIsInstance<AgentEvent.ModelChunk>().map { it.chunk }
            .filterIsInstance<StreamChunk.ToolCallDelta>().single()
        assertEquals(args, delta.argsDelta)
        assertEquals(listOf(delta.id), approvals)
        assertEquals(!allow, events.filterIsInstance<AgentEvent.ToolExecuted>().single().result.isError)
        if (allow) {
            val doc = store.listDocs().single()
            assertEquals(title, doc.title)
            assertEquals(content, doc.content)
            assertEquals(1, doc.version, "No same-title second write")
        } else assertTrue(store.listDocs().isEmpty())
    }

    private suspend fun runFixture(wire: String, store: InMemoryWorkspaceStore, approve: Approver): List<AgentEvent> {
        val tool = DocWriteTool(store).definition
        var turn = 0
        val engine = object : CompletionEngine {
            override val id = "synthetic-local"
            override fun stream(request: GenerateRequest) = flow {
                assertEquals(listOf(tool.schema), request.tools)
                if (turn++ == 0) {
                    val assembler = LocalToolCallAssembler(tools = request.tools)
                    assembler.start().forEach { emit(it) }
                    for (token in wire.chunked(1)) assembler.onToken(token).forEach { emit(it) }
                    assembler.finish(FinishReason.STOP, 12, 4).forEach { emit(it) }
                } else emit(StreamChunk.Finish(FinishReason.STOP))
            }
            override suspend fun stop() = Unit
        }
        return AgentLoop(engine, ToolRegistry(listOf(tool)),
            approval = ApprovalGate(approver = approve, mode = { ApprovalMode.MANUAL }), onDevice = true,
        ).run(GenerateRequest(model = "synthetic-local", messages = listOf(ChatMessage(Role.USER, "Synthetic QA fixture")),
            tools = listOf(tool.schema)), useDefaultTools = false).toList()
    }
}
