package dev.aiharness.agent

import dev.aiharness.core.engine.*
import dev.aiharness.core.session.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class TaskListLoopTest {
    private val schema = TaskListTool.definition.schema
    private val create = """{"action":"create","items":["Inspect fixture","Summarize"]}"""
    private fun update(v: Int, status: String, id: String = "item-1") =
        """{"action":"update","version":$v,"item_id":"$id","status":"$status"}"""
    private fun call(id: String, args: String, name: String = schema.name) =
        StreamChunk.BlockEnd(0, ContentBlock.ToolCall(id, name, args))
    private fun batch(vararg calls: StreamChunk) = calls.toList() + StreamChunk.Finish(FinishReason.TOOL_CALLS)
    private val stop = listOf(StreamChunk.Finish(FinishReason.STOP))
    private fun request(vararg schemas: ToolSchema) = GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "synthetic steps")), tools = schemas.toList())

    private open class FixtureEngine(private vararg val responses: List<StreamChunk>) : CompletionEngine {
        override val id = "fixture"
        val requests = mutableListOf<GenerateRequest>()
        override fun stream(request: GenerateRequest) = responses[requests.size].also { requests += request }.asFlow()
        override suspend fun stop() = Unit
    }

    @Test fun validatedUpdatesSeparateProposalFromCommit() {
        val state = TaskListController("t")
        for (raw in listOf("{}", "[]", create.dropLast(1) + ",\"turnId\":\"other\"}",
            """{"action":"create","items":[true]}""", """{"action":"create","items":[" "]}""",
            """{"action":"create","items":["${"x".repeat(241)}"]}""",
            """{"action":"create","items":[${List(11) { "\"x\"" }.joinToString()}]}""")) {
            assertTrue(state.propose("bad", raw).isError)
        }
        val initialized = assertNotNull(state.propose("c", create).taskList)
        assertTrue(state.propose("u", update(0, "IN_PROGRESS")).isError)
        state.commit("c", initialized)
        val started = assertNotNull(state.propose("u", update(0, "IN_PROGRESS")).taskList)
        state.commit("u", started)
        for (raw in listOf(create, update(0, "COMPLETED"), update(1, "invalid"),
            update(1, "COMPLETED", "unknown"), update(1, "IN_PROGRESS", "item-2"),
            update(1, "COMPLETED").replace(":1", ":\"1\""))) assertTrue(state.propose("other", raw).isError)
        assertTrue(state.propose("u", update(1, "COMPLETED")).isError)
        assertEquals(2, state.propose("new", update(1, "COMPLETED")).taskList?.version)
    }

    @Test fun snapshotsAreSavedBeforePublicationAndOrdinaryDenialKeepsOrder() = runTest {
        val ordinary = ToolDefinition(ToolSchema("fixture_write", "Fixture", "{}"), false,
            executor = ToolExecutor { error("Denied fixture must not execute") })
        val engine = FixtureEngine(batch(call("c", create)), batch(call("u", update(0, "IN_PROGRESS"))),
            batch(call("w", "{}", ordinary.name), call("b", update(1, "BLOCKED"))), stop)
        val store = InMemoryEventStore()
        val approvals = mutableListOf<String>()
        val gate = ApprovalGate(Approver { id, _, _ -> approvals += id; id != "w" }, mode = { ApprovalMode.MANUAL })
        val toolResults = mutableListOf<String>()
        AgentLoop(engine, ToolRegistry(listOf(TaskListTool.definition, ordinary)), gate,
            eventStore = store, taskListEnabled = true).run(request(schema, ordinary.schema)).collect { event ->
            if (event is AgentEvent.ToolExecuted) {
                toolResults += event.call.id
                val saved = store.events("session").last().event as SessionEvent.ToolResult
                assertEquals(saved.taskList, event.result.taskList)
                assertEquals(event.call.id == "w", event.result.isError)
            }
        }
        assertEquals(listOf("c", "u", "w", "b"), approvals)
        assertEquals(approvals, toolResults)
        assertEquals(approvals, engine.requests.last().messages.filter { it.role == Role.TOOL }.map { it.toolCallId })
        val display = assertNotNull(TaskListProjection.derive(store.events("session")))
        assertEquals(TaskItemStatus.BLOCKED, display.snapshot.items.first().status)
        assertFalse(display.interrupted)
        assertFalse(engine.requests.last().messages.filter { it.role == Role.TOOL }.any { "Inspect fixture" in it.content })
    }

    @Test fun disabledAbsentDeviceTextOnlyAndImpostorCannotUpdate() = runTest {
        for (mode in listOf("disabled", "absent", "device", "text", "impostor", "implicit")) {
            val store = InMemoryEventStore()
            val engine = if (mode == "text") object : FixtureEngine(batch(call("c", create)), stop), TextOnlyEngine {}
                else FixtureEngine(batch(call("c", create)), stop)
            val impostor = TaskListTool.definition.copy(executor = ToolExecutor { error("must not execute") })
            val registry = ToolRegistry(listOf(if (mode == "impostor") impostor else TaskListTool.definition))
            registry.register(impostor)
            val request = if (mode in setOf("absent", "implicit")) request() else request(schema)
            val events = AgentLoop(engine, registry, eventStore = store, onDevice = mode == "device",
                taskListEnabled = mode != "disabled").run(request, useDefaultTools = mode == "implicit").toList()
            assertTrue(engine.requests.all { schema !in it.tools }, mode)
            assertTrue(events.filterIsInstance<AgentEvent.ToolExecuted>().single().result.isError, mode)
            assertNull(TaskListProjection.derive(store.events("session")), mode)
        }
    }

    @Test fun nestedCallCannotReachToolAndBudgetStopsFurtherUpdates() = runTest {
        var nested: ToolResult? = null
        // The fixture's registration receipt is neutral; an unknown script name would add
        // sensitive provenance and stop the second request at the unrelated privacy gate.
        val bridge = ToolDefinition(ToolSchema("script_register", "Fixture", "{}"), true, executor = object : ToolExecutor {
            override suspend fun execute(argumentsJson: String): ToolResult = error("use scoped bridge")
            override suspend fun executeWithTools(argumentsJson: String, invoker: ToolInvoker): ToolResult {
                nested = invoker.invoke(schema.name, create)
                return ToolResult("fixture")
            }
        })
        val engine = FixtureEngine(batch(call("script", "{}", bridge.name), call("c", create)),
            batch(call("u", update(0, "IN_PROGRESS"))))
        val store = InMemoryEventStore()
        AgentLoop(engine, ToolRegistry(listOf(bridge, TaskListTool.definition)), eventStore = store,
            taskListEnabled = true, config = AgentConfig(maxIterations = 1)).run(request(schema, bridge.schema)).toList()
        assertTrue(assertNotNull(nested).isError)
        assertEquals(listOf(listOf(schema, bridge.schema), emptyList()), engine.requests.map { it.tools })
        val display = assertNotNull(TaskListProjection.derive(store.events("session")))
        assertEquals(0, display.snapshot.version)
        assertEquals("task_list_budget", display.terminalReason)
    }

    @Test fun writeFailureAndCancellationDoNotPublishUnsavedUpdate() = runTest {
        for (cancel in listOf(false, true)) {
            val backing = InMemoryEventStore()
            val store = object : EventStore by backing {
                override fun append(sessionId: String, event: SessionEvent): LoggedEvent {
                    if ((event as? SessionEvent.ToolResult)?.taskList?.version == 1) {
                        if (cancel) throw CancellationException("synthetic stop") else error("synthetic write failure")
                    }
                    return backing.append(sessionId, event)
                }
            }
            val engine = FixtureEngine(batch(call("c", create)), batch(call("u", update(0, "IN_PROGRESS"))))
            val published = mutableListOf<Int>()
            val flow = AgentLoop(engine, ToolRegistry(listOf(TaskListTool.definition)), eventStore = store,
                taskListEnabled = true).run(request(schema))
            val thrown = runCatching { flow.collect { (it as? AgentEvent.ToolExecuted)?.result?.taskList?.let { s -> published += s.version } } }.exceptionOrNull()
            assertNotNull(thrown)
            assertEquals(cancel, thrown is CancellationException)
            assertEquals(listOf(0), published)
            val display = assertNotNull(TaskListProjection.derive(store.events("session")))
            assertEquals(0, display.snapshot.version)
            assertTrue(display.interrupted)
            val messages = MessageProjection.deriveMessages(store.events("session"))
            assertEquals(listOf("c", "u"), messages.filter { it.role == Role.TOOL }.map { it.toolCallId })
            assertTrue(messages.last().toolResultIsError)
        }
    }

    @Test fun rejectedFirstSnapshotRepairsMixedCallsWithoutExecutingThem() = runTest {
        val backing = InMemoryEventStore()
        val store = object : EventStore by backing {
            override fun append(sessionId: String, event: SessionEvent): LoggedEvent {
                if ((event as? SessionEvent.ToolResult)?.taskList != null) error("synthetic first save failure")
                return backing.append(sessionId, event)
            }
        }
        var executions = 0
        val ordinary = ToolDefinition(ToolSchema("fixture_write", "Fixture", "{}"), false,
            executor = ToolExecutor { executions++; ToolResult("executed") })
        val engine = FixtureEngine(batch(call("c", create), call("w", "{}", ordinary.name)))
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<IllegalStateException> {
            AgentLoop(engine, ToolRegistry(listOf(TaskListTool.definition, ordinary)), eventStore = store,
                taskListEnabled = true).run(request(schema, ordinary.schema)).toList(events)
        }
        assertEquals(0, executions)
        assertTrue(events.none { it is AgentEvent.ToolExecuted })
        val history = store.events("session")
        assertNull(TaskListProjection.derive(history))
        assertEquals(listOf("c", "w"), history.mapNotNull { (it.event as? SessionEvent.ToolResult)?.callId })
        assertEquals("ERROR", (history.last().event as SessionEvent.TurnEnd).reason)
    }

    @Test fun initialHistoryIsNeutralButTheCurrentTurnsExactToolsAreFedBack() = runTest {
        val source = LocalContentSource.RECORDING
        val ordinary = ChatMessage(Role.TOOL, "fixture actual", toolCallId = "real", localSources = setOf(source))
        val old = listOf(ChatMessage(Role.USER, "earlier"), ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(
            ToolCallRef("old", schema.name, create), ToolCallRef("real", "calculate", "{}"),
        )), ordinary)
        val engine = FixtureEngine(batch(call("new", create)), stop)
        val request = request(schema).let { it.copy(messages = old + it.messages) }
        AgentLoop(engine, ToolRegistry(listOf(TaskListTool.definition)), eventStore = InMemoryEventStore(),
            taskListEnabled = true, authorizeLocalContent = { true }).run(request).toList()
        val initial = engine.requests.first().messages
        assertEquals("{}", initial[1].toolCalls.first().argumentsJson)
        assertEquals(ordinary, initial.single { it.toolCallId == "real" })
        assertEquals("TASK_LIST_HISTORY", initial.single { it.toolCallId == "old" }.content)
        val followUp = engine.requests.last().messages
        assertEquals(create, followUp.flatMap { it.toolCalls }.single { it.id == "new" }.argumentsJson)
        assertEquals("version=0; item_ids=item-1,item-2", followUp.single { it.toolCallId == "new" }.content)
    }

    @Test fun listApprovalDenialAndDynamicImpostorDoNotAdvanceCursor() = runTest {
        val register = ToolDefinition(ToolSchema("script_register", "Fixture", "{}"), true,
            executor = ToolExecutor { ToolResult("registered fixture") })
        val impostor = TaskListTool.definition.copy(executor = ToolExecutor { error("Unexpected execution") })
        val registry = ToolRegistry(listOf(register, TaskListTool.definition))
        val engine = FixtureEngine(batch(call("deny", create), call("register", "{}", register.name)),
            batch(call("c", create), call("u", update(0, "COMPLETED"))), stop)
        val store = InMemoryEventStore()
        var refreshed = false
        val approvals = ApprovalGate(Approver { id, _, _ -> id != "deny" }, mode = { ApprovalMode.MANUAL })
        val results = AgentLoop(engine, registry, approvals, eventStore = store, taskListEnabled = true,
            refreshDynamicTools = { refreshed = true; listOf(impostor) },
        ).run(request(schema, register.schema)).toList().filterIsInstance<AgentEvent.ToolExecuted>()
        assertTrue(refreshed)
        assertSame(TaskListTool.definition, registry.get(schema.name))
        assertTrue(results.first().result.isError)
        assertEquals(listOf(0, 1), results.mapNotNull { it.result.taskList?.version })
        assertEquals(TaskItemStatus.COMPLETED, TaskListProjection.derive(store.events("session"))?.snapshot?.items?.first()?.status)
    }
}
