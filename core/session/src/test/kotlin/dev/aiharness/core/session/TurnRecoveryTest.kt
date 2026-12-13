package dev.aiharness.core.session

import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.ToolCallRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 进程被杀恢复（计划书 §3.4，interruptedTurnClosers）：未闭合 turn 补合成 tool 错误 + turn/end。 */
class TurnRecoveryTest {

    private fun log(vararg events: SessionEvent): List<LoggedEvent> =
        events.mapIndexed { i, e -> LoggedEvent((i + 1).toLong(), 0L, "s", e) }

    @Test
    fun unclosedTurnWithPendingToolCall() {
        val synthetic = TurnRecovery.closeInterruptedTurns(
            log(
                SessionEvent.TurnStart("t1"),
                SessionEvent.UserMessage("算"),
                SessionEvent.AssistantStep("", toolCalls = listOf(ToolCallRef("c1", "calculate", "{}"))),
                // 无 ToolResult、无 TurnEnd → 进程中断
            )
        )
        assertEquals(2, synthetic.size)
        val tr = synthetic[0] as SessionEvent.ToolResult
        assertEquals("c1", tr.callId)
        assertTrue(tr.isError)
        val te = synthetic[1] as SessionEvent.TurnEnd
        assertEquals("t1", te.turnId)
    }

    @Test
    fun closedTurnUntouched() {
        val synthetic = TurnRecovery.closeInterruptedTurns(
            log(
                SessionEvent.TurnStart("t1"),
                SessionEvent.AssistantStep("", toolCalls = listOf(ToolCallRef("c1", "calculate", "{}"))),
                SessionEvent.ToolResult("c1", "1035"),
                SessionEvent.TurnEnd("t1", "stop"),
            )
        )
        assertTrue(synthetic.isEmpty())
    }

    @Test
    fun unclosedTurnNoToolCallsOnlyTurnEnd() {
        val synthetic = TurnRecovery.closeInterruptedTurns(log(SessionEvent.TurnStart("t1"), SessionEvent.UserMessage("hi")))
        assertEquals(1, synthetic.size)
        assertTrue(synthetic[0] is SessionEvent.TurnEnd)
    }

    @Test
    fun answeredToolCallNoSyntheticResult() {
        val synthetic = TurnRecovery.closeInterruptedTurns(
            log(
                SessionEvent.TurnStart("t1"),
                SessionEvent.AssistantStep("", toolCalls = listOf(ToolCallRef("c1", "calculate", "{}"))),
                SessionEvent.ToolResult("c1", "1035"),
                // 无 TurnEnd → 中断但工具已答
            )
        )
        assertEquals(1, synthetic.size)
        assertTrue(synthetic[0] is SessionEvent.TurnEnd)
    }

    @Test
    fun onlyUnansweredTodoWritesAreUncertainAfterInterruption() {
        val calls = listOf(
            ToolCallRef("write", "todo_create", "{}"), ToolCallRef("read", "todo_query", "{}"),
            ToolCallRef("script", "script_fixture", "{}"), ToolCallRef("answered", "todo_delete", "{}"),
        )
        val todo = dev.aiharness.core.engine.LocalContentSource.TODO
        val repairs = TurnRecovery.closeInterruptedTurns(log(
            SessionEvent.TurnStart("t1"),
            SessionEvent.AssistantStep("", toolCalls = calls, localSources = setOf(todo), nestedTodoWriteCallIds = setOf("script")),
            SessionEvent.ToolResult("answered", "applied", localSources = setOf(todo)),
        )).filterIsInstance<SessionEvent.ToolResult>().associateBy { it.callId }
        assertEquals(setOf("write", "read", "script"), repairs.keys)
        assertEquals(setOf("write", "script"), repairs.filterValues { "结果未确认，请先到待办页核对" in it.content }.keys)
        assertTrue(repairs.values.all { it.isError && todo in it.localSources })
    }

    @Test
    fun multipleTurnsOnlyUnclosedRecovered() {
        val synthetic = TurnRecovery.closeInterruptedTurns(
            log(
                SessionEvent.TurnStart("t1"),
                SessionEvent.AssistantStep("答"),
                SessionEvent.TurnEnd("t1", "stop"),
                SessionEvent.TurnStart("t2"),
                SessionEvent.AssistantStep("", toolCalls = listOf(ToolCallRef("c2", "calculate", "{}"))),
            )
        )
        // 仅 t2 未闭合 → ToolResult(c2) + TurnEnd(t2)
        assertEquals(2, synthetic.size)
        assertEquals("c2", (synthetic[0] as SessionEvent.ToolResult).callId)
        assertEquals("t2", (synthetic[1] as SessionEvent.TurnEnd).turnId)
    }

    @Test
    fun taskListRepairRetriesOnlyMissingReceiptsAndDeduplicatesCallIds() {
        val store = InMemoryEventStore()
        fun append(event: SessionEvent) = store.append("s", event)
        val task = ToolCallRef("plan", TASK_LIST_TOOL_NAME, "{}")
        append(SessionEvent.TurnStart("latest"))
        append(SessionEvent.AssistantStep("", toolCalls = listOf(task, task, ToolCallRef("ordinary", "calculate", "{}"))))
        append(SessionEvent.TurnEnd("unrelated", "STOP"))
        val first = TurnRecovery.closeInterruptedTurns(store.events("s"), taskListOnly = true)
        assertEquals(listOf("plan", "ordinary"), first.filterIsInstance<SessionEvent.ToolResult>().map { it.callId })
        append(first.first()) // Simulate storage failure after the first successful append.
        val retry = TurnRecovery.closeInterruptedTurns(store.events("s"), taskListOnly = true)
        assertEquals(listOf("ordinary"), retry.filterIsInstance<SessionEvent.ToolResult>().map { it.callId })
        assertEquals("latest", (retry.last() as SessionEvent.TurnEnd).turnId)
        retry.forEach(::append)
        assertTrue(TurnRecovery.closeInterruptedTurns(store.events("s"), taskListOnly = true).isEmpty())
    }

    @Test
    fun taskListRecoveryDoesNotRepairDiscardedOrSupersededTurns() {
        val call = ToolCallRef("plan", TASK_LIST_TOOL_NAME, "{}")
        val events = log(
            SessionEvent.TurnStart("old"),
            SessionEvent.AssistantStep("", toolCalls = listOf(call)),
            SessionEvent.HistoryRewind(2),
            SessionEvent.TurnStart("new"),
            SessionEvent.AssistantStep("", toolCalls = listOf(call)),
        )
        assertTrue(TurnRecovery.closeInterruptedTurns(events, expectedTurnId = "old").isEmpty())
        val repairs = TurnRecovery.closeInterruptedTurns(events, taskListOnly = true)
        assertEquals("new", (repairs.last() as SessionEvent.TurnEnd).turnId)
        assertTrue(TurnRecovery.closeInterruptedTurns(events.take(3), taskListOnly = true).isEmpty())
    }

    @Test
    fun recoveryAppendThenProjectionContinues() {
        val store = InMemoryEventStore()
        store.append("s", SessionEvent.TurnStart("t1"))
        store.append("s", SessionEvent.AssistantStep("", toolCalls = listOf(ToolCallRef("c1", "calculate", "{}"))))
        // 模拟进程杀断 → 恢复补合成 → append 落库 → 投影含错误结果，会话可继续
        TurnRecovery.closeInterruptedTurns(store.events("s")).forEach { store.append("s", it) }
        val msgs = MessageProjection.deriveMessages(store.events("s"))
        assertTrue(msgs.any { it.role == Role.TOOL && it.toolCallId == "c1" })
    }
}