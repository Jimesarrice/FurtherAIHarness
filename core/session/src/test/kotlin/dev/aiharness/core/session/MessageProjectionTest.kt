package dev.aiharness.core.session

import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.ToolCallRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** deriveMessages 投影（计划书 §3.4，模型可见⟺已落库）：对话投影 / tool 对 / 非对话不投影 / compaction 遮蔽。 */
class MessageProjectionTest {

    private fun log(vararg events: SessionEvent): List<LoggedEvent> =
        events.mapIndexed { i, e -> LoggedEvent((i + 1).toLong(), 0L, "s", e) }

    @Test
    fun `legacy recording tool propagates through summary and fork`() {
        val events = log(
            SessionEvent.AssistantStep("", toolCalls = listOf(ToolCallRef("record", "file_read", """{"path":"meetings\\example\\transcript.md"}"""))),
            SessionEvent.ToolResult("record", "synthetic transcript"),
            SessionEvent.AssistantStep("synthetic reply"),
            SessionEvent.CompactionSummary("synthetic summary", 3),
        )
        val sources = setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING)
        assertEquals(sources, MessageProjection.deriveMessages(events.dropLast(1))[1].localSources)
        assertEquals(sources, MessageProjection.deriveMessages(events.dropLast(1)).last().localSources)
        assertEquals(sources, MessageProjection.deriveMessages(events).single().localSources)
        assertEquals(sources, (SessionFork.conversation(events, 0).single() as SessionEvent.UserMessage).localSources)
    }

    @Test
    fun legacyAttachmentsAndOfficeReadsRetainCategoriesAfterCompaction() {
        val events = log(
            SessionEvent.UserMessage("photo", imagePaths = listOf("fixture.jpg")),
            SessionEvent.AssistantStep("", toolCalls = listOf(ToolCallRef("doc", "office_read", "{}"))),
            SessionEvent.ToolResult("doc", "synthetic document"),
            SessionEvent.CompactionSummary("summary", 3),
        )
        assertEquals(setOf(dev.aiharness.core.engine.LocalContentSource.MEDIA, dev.aiharness.core.engine.LocalContentSource.DOCUMENT),
            MessageProjection.deriveMessages(events).single().localSources)
    }

    @Test
    fun projectsUserAssistant() {
        val msgs = MessageProjection.deriveMessages(log(SessionEvent.UserMessage("问题"), SessionEvent.AssistantStep("回答")))
        assertEquals(2, msgs.size)
        assertEquals(Role.USER, msgs[0].role)
        assertEquals("问题", msgs[0].content)
        assertEquals(Role.ASSISTANT, msgs[1].role)
        assertEquals("回答", msgs[1].content)
    }

    @Test
    fun reasoningSurvivesProjection() {
        val msgs = MessageProjection.deriveMessages(
            log(SessionEvent.AssistantStep("回答", reasoning = "思考过程"))
        )
        assertEquals("思考过程", msgs.single().reasoning)
    }

    @Test
    fun toolPairProjected() {
        val msgs = MessageProjection.deriveMessages(
            log(
                SessionEvent.UserMessage("算"),
                SessionEvent.AssistantStep("", toolCalls = listOf(ToolCallRef("c1", "calculate", "{}"))),
                SessionEvent.ToolResult("c1", "1035"),
            )
        )
        assertEquals(3, msgs.size)
        assertEquals("c1", msgs[1].toolCalls[0].id)
        assertEquals(Role.TOOL, msgs[2].role)
        assertEquals("c1", msgs[2].toolCallId)
        assertEquals("1035", msgs[2].content)
    }

    @Test
    fun toolErrorsKeepTheirStatusInHistory(){
        val messages=MessageProjection.deriveMessages(log(SessionEvent.ToolResult("a","PDF_NOT_FOUND",true),SessionEvent.ToolResult("b","ok",false)))
        assertTrue(messages[0].toolResultIsError);assertFalse(messages[1].toolResultIsError)
    }

    @Test
    fun nonConversationEventsProduceNoMessages() {
        val msgs = MessageProjection.deriveMessages(
            log(
                SessionEvent.ModelSelection("m"),
                SessionEvent.ToolApproval("c1", "calculate", true),
                SessionEvent.LlmRetry(1, 500, "rate limit"),
                SessionEvent.TurnStart("t1"),
                SessionEvent.TurnEnd("t1", "stop"),
            )
        )
        assertTrue(msgs.isEmpty())
    }

    @Test
    fun compactionMasksOldRange() {
        val msgs = MessageProjection.deriveMessages(
            log(
                SessionEvent.UserMessage("旧1"),                              // seq1
                SessionEvent.AssistantStep("旧答"),                           // seq2
                SessionEvent.CompactionSummary("这是摘要", maskThroughSeq = 2), // seq3
                SessionEvent.UserMessage("新问"),                             // seq4
            )
        )
        assertEquals(2, msgs.size)
        assertTrue(msgs[0].content.contains("这是摘要"))
        assertEquals("新问", msgs[1].content)
        assertFalse(msgs.any { it.content == "旧1" || it.content == "旧答" })
    }

    @Test
    fun onlyExactlyRecognizableLegacySummaryReceiptsAreNeutralized() {
        val plan = ToolCallRef("plan", TASK_LIST_TOOL_NAME, "{\"fixture\":\"hidden argument\"}")
        val ordinary = ToolCallRef("ordinary", "calculate", "{}")
        val old = arrayOf(
            SessionEvent.UserMessage("fixture user"),
            SessionEvent.AssistantStep("fixture answer", toolCalls = listOf(plan, ordinary)),
            SessionEvent.ToolResult("plan", "fixture private receipt"),
            SessionEvent.ToolResult("ordinary", "fixture ordinary receipt"),
        )
        val legacy = "USER: fixture user\nASSISTANT: fixture answer\nTOOL: fixture private receipt\nTOOL: fixture ordinary receipt"
        val exact = MessageProjection.deriveMessages(log(*old, SessionEvent.CompactionSummary(legacy, 4))).single()
        assertTrue("TOOL: TASK_LIST_HISTORY" in exact.content)
        assertTrue("TOOL: fixture ordinary receipt" in exact.content)
        assertFalse("fixture private receipt" in exact.content)
        val prose = "Ordinary prose: fixture private receipt"
        assertTrue(prose in MessageProjection.deriveMessages(log(*old, SessionEvent.CompactionSummary(prose, 4))).single().content)
    }

    @Test
    fun historyRewindDropsEditedBranchAndKeepsNewTail() {
        val msgs = MessageProjection.deriveMessages(
            log(
                SessionEvent.UserMessage("旧问题"),        // seq1
                SessionEvent.AssistantStep("旧回答"),     // seq2
                SessionEvent.UserMessage("要改的问题"),   // seq3
                SessionEvent.AssistantStep("要丢的回答"), // seq4
                SessionEvent.HistoryRewind(fromSeq = 3),  // seq5
                SessionEvent.UserMessage("改后的问题"),   // seq6
                SessionEvent.AssistantStep("新回答"),     // seq7
            )
        )
        assertEquals(listOf("旧问题", "旧回答", "改后的问题", "新回答"), msgs.map { it.content })
    }

    @Test
    fun projectedEntriesExposeSeqAndMarkSyntheticSummary() {
        val entries = MessageProjection.deriveEntries(
            log(
                SessionEvent.UserMessage("旧"),                                      // seq1
                SessionEvent.CompactionSummary("摘要", maskThroughSeq = 1),          // seq2
                SessionEvent.UserMessage("新"),                                      // seq3
            )
        )
        assertEquals(2, entries.size)
        assertTrue(entries[0].seq == null)
        assertTrue(entries[0].message.content.contains("摘要"))
        assertEquals(3L, entries[1].seq)
        assertEquals("新", entries[1].message.content)
    }

    @Test
    fun emptyEventsEmpty() {
        assertTrue(MessageProjection.deriveMessages(emptyList()).isEmpty())
    }

    @Test
    fun reasoningNotInProjectedContent() {
        val msgs = MessageProjection.deriveMessages(log(SessionEvent.AssistantStep("正文", reasoning = "思考过程")))
        assertEquals("正文", msgs[0].content)
        assertFalse(msgs[0].content.contains("思考过程"))
    }
    @Test
    fun rewindInvalidatesSummaryFromDiscardedBranch() {
        val messages = MessageProjection.deriveMessages(log(
            SessionEvent.UserMessage("keep"),
            SessionEvent.UserMessage("discard"),
            SessionEvent.CompactionSummary("includes discarded text", maskThroughSeq = 2),
            SessionEvent.HistoryRewind(2),
            SessionEvent.UserMessage("replacement"),
        ))
        assertEquals(listOf("keep", "replacement"), messages.map { it.content })
    }

}