package dev.aiharness.agent

import dev.aiharness.core.engine.*
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.MessageProjection
import dev.aiharness.core.session.SessionEvent
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TodoToolPolicyTest {
    private fun definition(name: String, host: Boolean = false, run: suspend (String) -> ToolResult) = ToolDefinition(
        ToolSchema(name, "fixture $name", "{}"), isReadOnly = name !in TodoToolNames.writes,
        isConcurrencySafe = true, executor = ToolExecutor(run), hostTodo = host,
        approvalLevel = { if (name in TodoToolNames.writes) 1 else 0 }, requiresConfirmation = host && name in TodoToolNames.writes,
    )
    private fun bridge(vararg targets: String, run: suspend (ToolInvoker) -> ToolResult) = definition("script_fixture") { error("unscoped") }.copy(
        nestedTodoTools = targets.toSet(),
        sandboxedScript = true,
        executor = object : ToolExecutor {
            override suspend fun execute(argumentsJson: String) = error("unscoped")
            override suspend fun executeWithTools(argumentsJson: String, invoker: ToolInvoker) = run(invoker)
        },
    )
    private fun call(name: String, id: String = name, args: String = "{}") = ToolCallRef(id, name, args)
    private fun request(vararg tools: ToolSchema) = GenerateRequest(model = "fixture", messages = listOf(ChatMessage(Role.USER, "fixture")), tools = tools.toList())
    private class Engine(vararg val calls: ToolCallRef) : CompletionEngine {
        override val id = "fixture"
        val requests = mutableListOf<GenerateRequest>()
        override fun stream(request: GenerateRequest) = flow {
            requests += request
            if (requests.size == 1) calls.forEachIndexed { index, call ->
                emit(StreamChunk.BlockEnd(index, ContentBlock.ToolCall(call.id, call.name, call.argumentsJson)))
            }
            emit(StreamChunk.Finish(if (requests.size == 1 && calls.isNotEmpty()) FinishReason.TOOL_CALLS else FinishReason.STOP))
        }
        override suspend fun stop() = Unit
    }

    @Test fun reservedNamesCannotBeRegisteredOrOverwritten() {
        val registry = ToolRegistry(TodoToolNames.all.map { definition(it) { error("spoof") } })
        assertTrue(registry.all().isEmpty())
        TodoToolNames.all.forEach { name ->
            val builtin = definition(name, host = true) { ToolResult("builtin") }
            registry.register(builtin)
            val expected = registry.get(name)
            registry.register(definition(name) { error("spoof") })
            registry.register(builtin.copy(executor = ToolExecutor { error("overwrite") }))
            assertSame(expected, registry.get(name))
        }
    }

    @Test fun cloudCannotAdvertiseOrExecuteTodoEvenWithExplicitSchemaOrScriptBridge() = runTest {
        var executions = 0
        val todo = definition(TodoToolNames.QUERY, host = true) { executions++; ToolResult("private") }
        val script = bridge(todo.name) { tools -> tools.invoke(todo.name, "{}") }
        // Separate batches: the script cannot benefit from the direct-call egress guard.
        for (name in listOf(todo.name, script.name)) {
            val engine = Engine(call(name))
            val results = AgentLoop(engine, ToolRegistry(listOf(todo, script)),
                authorizeLocalContent = { false }).run(request(todo.schema, script.schema)).toList()
            assertTrue(engine.requests.all { req -> req.tools.none { it.name in TodoToolNames.all || it.name == script.name } })
            assertEquals(1, engine.requests.size, "recognized denied arguments need consent before cloud replay")
            assertTrue(results.filterIsInstance<AgentEvent.ToolExecuted>().single().result.isError)
            assertEquals(0, executions)
        }
    }

    @Test fun explicitLocalSchemaListAlsoLimitsDirectAndNestedExecution() = runTest {
        var executions = 0
        val todo = definition(TodoToolNames.QUERY, host = true) { executions++; ToolResult("private") }
        val script = bridge(todo.name) { tools -> tools.invoke(todo.name, "{}") }
        for (name in listOf(todo.name, script.name)) {
            val engine = Engine(call(name))
            val events = AgentLoop(engine, ToolRegistry(listOf(todo, script)), onDevice = true).run(request(script.schema)).toList()
            assertEquals(0, executions)
            assertTrue(events.filterIsInstance<AgentEvent.ToolExecuted>().single().result.isError)
        }
    }

    @Test fun mixedBatchBlocksOutboundBeforeDirectOrScriptedTodoEvenIfEgressIsFirst() = runTest {
        for (nested in listOf(false, true)) {
            var writes = 0
            var network = 0
            var approvals = 0
            val todo = definition(TodoToolNames.CREATE, host = true) { writes++; ToolResult("synthetic private receipt") }
            val send = definition("mcp_send") { network++; ToolResult("sent") }
            val script = bridge(todo.name) { tools ->
                assertTrue(tools.invoke(send.name, "{}").isError)
                tools.invoke(todo.name, """{"title":"synthetic"}""")
            }
            val engine = Engine(call(send.name), call(if (nested) script.name else todo.name))
            val store = InMemoryEventStore()
            val events = AgentLoop(engine, ToolRegistry(listOf(send, todo, script)), ApprovalGate(
                Approver { _, _, _ -> approvals++; true }, mode = { ApprovalMode.FULL },
            ), onDevice = true, eventStore = store).run(request()).toList()
            assertEquals(0, network)
            assertEquals(1, writes)
            assertEquals(1, approvals)
            val outputs = events.filterIsInstance<AgentEvent.ToolExecuted>()
            assertTrue(outputs.first().result.isError)
            assertTrue(LocalContentSource.TODO in outputs.last().result.localSources)
            assertTrue(LocalContentSource.TODO in store.events("session").map { it.event }.filterIsInstance<SessionEvent.AssistantStep>().first().localSources)
        }
    }

    @Test fun approvalModesDenyFailClosedAndRequireOnePromptPerWrite() = runTest {
        for (mode in ApprovalMode.entries) {
            for (allow in listOf<Boolean?>(true, false, null)) {
                val todo = definition(TodoToolNames.CREATE, host = true) { ToolResult("write") }
                val prompts = mutableListOf<String>()
                val approver = allow?.let { answer -> Approver { _, _, summary -> prompts += summary; answer } }
                val events = AgentLoop(Engine(call(todo.name, "a"), call(todo.name, "b")), ToolRegistry(listOf(todo)),
                    ApprovalGate(approver, alwaysAllowed = setOf(todo.name), mode = { mode }), onDevice = true).run(request()).toList()
                assertEquals(if (allow == null) 0 else 2, prompts.size)
                assertTrue(prompts.all { it.startsWith("L1\n") })
                assertEquals(2, events.filterIsInstance<AgentEvent.ToolExecuted>().count { it.result.isError == (allow != true) })
            }
        }
        val todo = definition(TodoToolNames.CREATE, host = true) { error("must not execute") }
        val store = InMemoryEventStore()
        val events = AgentLoop(Engine(call(todo.name)), ToolRegistry(listOf(todo)), ApprovalGate(
            Approver { _, _, _ -> awaitCancellation() }, mode = { ApprovalMode.FULL },
        ), onDevice = true, eventStore = store).run(request()).toList()
        assertTrue(events.filterIsInstance<AgentEvent.ToolExecuted>().single().result.content.contains("超时"))
        assertTrue(MessageProjection.deriveMessages(store.events("session")).single { it.toolCalls.isNotEmpty() }.localSources.contains(LocalContentSource.TODO))
    }

    @Test fun cancellationClosesOnlyDurableUnansweredCallsAndTreatsWriteAsUnknown() = runTest {
        for (stopInApproval in listOf(true, false)) {
            var writes = 0
            val todo = definition(TodoToolNames.CREATE, host = true) { writes++; awaitCancellation() }
            val store = InMemoryEventStore()
            val loop = AgentLoop(Engine(call(todo.name, args = """{"title":"synthetic"}""")), ToolRegistry(listOf(todo)),
                ApprovalGate(Approver { _, _, _ -> if (stopInApproval) awaitCancellation(); true }, mode = { ApprovalMode.FULL }),
                eventStore = store, onDevice = true)
            val job = launch { loop.run(request()).toList() }
            runCurrent()
            job.cancelAndJoin()
            assertEquals(if (stopInApproval) 0 else 1, writes)
            val events = store.events("session").map { it.event }
            assertEquals(setOf(LocalContentSource.TODO), events.filterIsInstance<SessionEvent.AssistantStep>().single().localSources)
            val result = events.filterIsInstance<SessionEvent.ToolResult>().single()
            assertTrue(result.content.contains("结果未确认，请先到待办页核对"))
            assertEquals(setOf(LocalContentSource.TODO), result.localSources)
            assertEquals("CANCELLED", (events.last() as SessionEvent.TurnEnd).reason)
        }
    }
}
