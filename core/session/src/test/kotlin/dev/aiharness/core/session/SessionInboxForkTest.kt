package dev.aiharness.core.session

import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.ToolCallRef
import kotlin.test.*
import org.junit.Test

class SessionInboxForkTest {
    private fun log(vararg events:SessionEvent)=events.mapIndexed{index,event->LoggedEvent((index+1).toLong(),index.toLong(),"source",event)}

    @Test fun `queue survives replay and claim is atomic with user message`(){
        val first=PendingInput("a","followup",listOf("/local/image.png"))
        val second=PendingInput("b","steer")
        val events=log(SessionEvent.InboxPut(first),SessionEvent.InboxPut(second),SessionEvent.InboxPut(second.copy(nextStep=true)))
        assertEquals(listOf(first,second.copy(nextStep=true)),SessionInbox.derive(events))
        val claimed=events+LoggedEvent(4,4,"source",SessionEvent.UserMessage(second.text,inboxId="b"))
        assertEquals(listOf(first),SessionInbox.derive(claimed))
        assertEquals(listOf("steer"),MessageProjection.deriveMessages(claimed).map{it.content})
        assertEquals(emptyList(),SessionInbox.derive(claimed+LoggedEvent(5,5,"source",SessionEvent.InboxRemove("a"))))
    }

    @Test fun `fork at pending call closes pairs without replaying tool`(){
        val call=ToolCallRef("call","doc_write","{}")
        val source=log(SessionEvent.UserMessage("write"),SessionEvent.AssistantStep("draft",reasoning="r".repeat(24_000),toolCalls=listOf(call)),SessionEvent.ToolResult(call.id,"original result"),SessionEvent.UserMessage("later"))
        val fork=SessionFork.conversation(source,1)
        val derived=MessageProjection.deriveMessages(log(*fork.toTypedArray()))
        assertEquals(listOf(Role.USER,Role.ASSISTANT,Role.TOOL),derived.map{it.role})
        assertEquals(24_000,derived[1].reasoning.length)
        assertTrue(derived.last().toolResultIsError)
        assertEquals("call",derived.last().toolCallId)
        assertEquals(4,MessageProjection.deriveMessages(source).size)
    }

    @Test fun `fork with completed result copies exact source and excludes later messages`(){
        val source=log(SessionEvent.UserMessage("before"),SessionEvent.AssistantStep("",toolCalls=listOf(ToolCallRef("x","calculate","{}"))),SessionEvent.ToolResult("x","42"),SessionEvent.UserMessage("after"))
        val fork=MessageProjection.deriveMessages(log(*SessionFork.conversation(source,2).toTypedArray()))
        assertEquals("42",fork.last().content)
        assertFalse(fork.last().toolResultIsError)
        assertFalse(fork.any{it.content=="after"})
    }

    @Test fun `host draft metadata never projects and recording provenance survives inbox fork and rewind`() {
        val sources = setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING)
        val input = PendingInput("voice", "synthetic dictation", localSources = sources)
        val events = log(SessionEvent.DraftSources("r", sources), SessionEvent.InboxPut(input),
            SessionEvent.InboxPut(input.copy(nextStep = true)),
            SessionEvent.UserMessage(input.text, inboxId = input.id, localSources = input.localSources))
        assertTrue(SessionInbox.derive(events).isEmpty())
        val messages = MessageProjection.deriveMessages(events)
        assertEquals(1, messages.size)
        assertEquals(sources, messages.single().localSources)
        val fork = SessionFork.conversation(events, 0)
        assertEquals(listOf(SessionEvent.UserMessage(input.text, localSources = sources)), fork)
        assertEquals(sources, MessageProjection.deriveMessages(log(*fork.toTypedArray())).single().localSources)
    }

    @Test fun `fork respects rewound visible branch`(){
        val events=log(SessionEvent.UserMessage("old"),SessionEvent.AssistantStep("discard"),SessionEvent.HistoryRewind(1),SessionEvent.UserMessage("new"))
        assertEquals(listOf(SessionEvent.UserMessage("new")),SessionFork.conversation(events,0))
    }
}
