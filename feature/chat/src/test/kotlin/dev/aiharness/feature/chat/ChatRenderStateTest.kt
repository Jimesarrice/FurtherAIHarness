package dev.aiharness.feature.chat

import dev.aiharness.agent.AgentEvent
import dev.aiharness.core.engine.AssistantDisplayPart
import dev.aiharness.core.engine.AssistantPartKind
import dev.aiharness.core.engine.ChatMedia
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class ChatRenderStateTest {
    @Test
    fun `collapsed reasoning deltas do not request another bottom jump`() {
        val transcript = LiveTranscript().reduce(AgentEvent.ModelChunk(StreamChunk.ReasoningDelta(0, "first")))
        val more = transcript.reduce(AgentEvent.ModelChunk(StreamChunk.ReasoningDelta(0, " second")))
        val reply = more.reduce(AgentEvent.ModelChunk(StreamChunk.TextDelta(1, "answer")))
        val firstVisible = visibleLiveParts(transcript.parts)
        val moreVisible = visibleLiveParts(more.parts)
        val replyVisible = visibleLiveParts(reply.parts)
        assertEquals(chatFollowContent(firstVisible), chatFollowContent(moreVisible))
        assertNotEquals(chatFollowContent(moreVisible), chatFollowContent(replyVisible))
        assertEquals(0, activeChatReasoningIndex(true, moreVisible))
        assertNull(activeChatReasoningIndex(false, moreVisible))
        assertNull(activeChatReasoningIndex(true, replyVisible))
    }

    @Test
    fun `group status counts approval failure pending and success independently`() {
        val approval = ToolCardUi("a", "first", "{}")
        val pending = ToolCardUi("b", "second", "{}")
        val failed = ToolCardUi("c", "third", "{}", "error", isError = true)
        val succeeded = ToolCardUi("d", "fourth", "{}", "ok")
        assertEquals(ChatToolStatus(1, 1, 1, 1), chatToolStatus(listOf(approval, pending, failed, succeeded), "a"))
        assertEquals(ChatToolStatus(0, 1, 2, 1), chatToolStatus(listOf(approval, pending, failed, succeeded), "c"))
    }

    @Test
    fun `ordered history emits typed media once ahead of thought and reply`() {
        val media = ChatMedia("/fixture.png", "image/png")
        val message = ChatMessage(Role.ASSISTANT, "answer", reasoning = "thought", media = listOf(media), displayParts = listOf(
            AssistantDisplayPart(AssistantPartKind.REASONING, 7), AssistantDisplayPart(AssistantPartKind.TEXT, 6),
        ))
        val rows = historyTimeline(listOf(message)).map { (it as HistoryTimelineRow.Message).message }
        assertEquals(listOf(media), rows.flatMap { it.media })
        assertEquals(listOf("", "thought", ""), rows.map { it.reasoning })
        assertEquals(listOf("", "", "answer"), rows.map { it.content })
    }
}
