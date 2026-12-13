package dev.aiharness.core.session

import dev.aiharness.core.engine.ToolCallRef
import kotlin.test.*

class TaskListProjectionTest {
    @Test fun rewindRecoveryAndForkDoNotResurrectSnapshots() {
        val store = InMemoryEventStore()
        fun append(event: SessionEvent) = store.append("parent", event)
        fun display() = TaskListProjection.derive(store.events("parent"))
        val first = TaskListSnapshot("a", 0, listOf(TaskListItem("item-1", "Fixture")))
        append(SessionEvent.TurnStart("a"))
        append(SessionEvent.UserMessage("synthetic"))
        append(SessionEvent.AssistantStep("", toolCalls = listOf(ToolCallRef("c", TASK_LIST_TOOL_NAME, "{}"))))
        append(SessionEvent.ToolResult("c", "version=0", taskList = first))
        append(SessionEvent.TurnEnd("a", "STOP"))
        val secondStart = append(SessionEvent.TurnStart("b"))
        append(SessionEvent.UserMessage("new synthetic"))
        append(SessionEvent.AssistantStep("", toolCalls = listOf(ToolCallRef("c", TASK_LIST_TOOL_NAME, "{}"))))
        val second = first.copy(turnId = "b")
        append(SessionEvent.ToolResult("c", "version=0", taskList = second))
        TurnRecovery.closeInterruptedTurns(store.events("parent")).forEach { append(it) }
        assertEquals(second, display()?.snapshot)
        assertTrue(assertNotNull(display()).interrupted)
        val messages = MessageProjection.deriveEntries(store.events("parent")).map { it.message }
        assertTrue(messages.none { "Fixture" in it.content })
        assertNull(TaskListProjection.derive(SessionFork.fromMessages(messages, messages.lastIndex)
            .mapIndexed { i, event -> LoggedEvent(i.toLong(), 0, "fork", event) }))
        append(SessionEvent.HistoryRewind(secondStart.seq))
        assertEquals(first, display()?.snapshot)
        assertFalse(assertNotNull(display()).interrupted)
        append(SessionEvent.HistoryRewind(1))
        assertNull(display())
    }

    @Test fun ordinaryTextWrongOwnershipAndInvalidHistoryCannotCreateCard() {
        val store = InMemoryEventStore()
        fun append(event: SessionEvent) = store.append("s", event)
        val snapshot = TaskListSnapshot("a", 0, listOf(TaskListItem("item-1", "Synthetic")))
        append(SessionEvent.TurnStart("a"))
        append(SessionEvent.AssistantStep("{\"taskList\":{}}", toolCalls = listOf(
            ToolCallRef("ordinary", "calculate", "{}"), ToolCallRef("reserved", TASK_LIST_TOOL_NAME, "{}"),
        )))
        append(SessionEvent.ToolResult("ordinary", "{\"taskList\":{}}", taskList = snapshot))
        append(SessionEvent.ToolResult("reserved", "bad owner", taskList = snapshot.copy(turnId = "b")))
        append(SessionEvent.ToolResult("reserved", "bad version", taskList = snapshot.copy(version = 1)))
        append(SessionEvent.TurnEnd("a", "STOP"))
        append(SessionEvent.ToolResult("reserved", "late", taskList = snapshot))
        assertNull(TaskListProjection.derive(store.events("s")))
    }
}
