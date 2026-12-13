package dev.aiharness.feature.chat

import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.agent.ToolInvoker
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.TodoToolNames
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingActionResponseParser
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MeetingActionsToolTest {
    private val meeting = MeetingView("meeting-1", "评审", "小林：周五前交稿。", "")
    private val args = """{"meeting_id":"meeting-1"}"""
    private val context = ToolExecutionContext("chat-1", "turn-1")
    private val noInvoke = ToolInvoker { _, _ -> error("Unexpected nested invocation") }

    @Test fun approvedTodoRechecksSourceAfterNestedApprovalAndNeverRetries() = runTest {
        var current = meeting
        var invoked = 0
        var cards = 0
        val invoker = object : ToolInvoker {
            override suspend fun invoke(name: String, argumentsJson: String): ToolResult = error("Unguarded write")
            override suspend fun invokeGuarded(name: String, argumentsJson: String, isCurrent: suspend () -> Boolean): ToolResult {
                invoked++
                assertEquals(TodoToolNames.CREATE, name)
                assertTrue(argumentsJson.contains("周五前"))
                assertFalse(argumentsJson.contains("dueAt"))
                assertFalse(argumentsJson.contains("猜测"))
                assertTrue(isCurrent())
                current = meeting.copy(transcript = "转写已编辑")
                assertFalse(isCurrent())
                return ToolResult("unknown", isError = true)
            }
        }
        val definition = tool(read = { current }, review = review(confirm = {
            cards++
            assertTrue(it.contains("评审（meeting-1）"))
            assertTrue(it.contains(meeting.transcript))
            assertTrue(it.contains("负责人：未记录"))
            true
        }), kinds = listOf("todo", "todo")).definition
        assertEquals(setOf(TodoToolNames.CREATE), definition.nestedTodoTools)
        assertEquals(1, definition.approvalLevel?.invoke(args))
        assertTrue(definition.requiresConfirmation)
        val result = definition.executor.executeWithContext(args, invoker, context)
        assertTrue(result.content.contains("不会重试"))
        assertFalse(result.content.contains(meeting.transcript))
        assertEquals(1, cards)
        assertEquals(1, invoked)
    }

    @Test fun timeoutAndDeclineDoNotInvokeEitherWritePath() = runTest {
        var cards = 0
        val tool = tool(review = review(confirm = {
            if (++cards == 1) false else awaitCancellation()
        }), kinds = listOf("todo", "schedule", "todo")).definition
        val result = tool.executor.executeWithContext(args, noInvoke, context)
        assertEquals(2, cards)
        assertTrue(result.content.contains("超时"))
        assertTrue(result.awaitUser)
    }

    @Test fun cloudConsentPrecedesExtractionAndScheduleOnlyHandsOff() = runTest {
        val order = mutableListOf<String>()
        val review = review(confirm = { order += "card"; true }, schedule = { snapshot, batch, index ->
            assertEquals(snapshot.source, batch.source)
            assertEquals(0, index)
            assertNull(batch.candidates.single().assigneeText)
            order += "editor"
            true
        })
        for (allowed in listOf(false, true)) {
            order.clear()
            val tool = MeetingActionsTool({ meeting }, false, false, { order += "consent"; allowed },
                { order += "extract"; parse(it, listOf("schedule")) }, { review }, 1000).definition
            assertTrue(tool.nestedTodoTools.isEmpty())
            val result = tool.executor.executeWithContext(args, noInvoke, context)
            assertEquals(!allowed, result.isError)
            assertEquals(if (allowed) listOf("consent", "extract", "card", "editor") else listOf("consent"), order)
            if (allowed) assertTrue(result.content.contains("未确认保存"))
        }
    }

    @Test fun rejectsExtraFieldsWrongMeetingAndForgedCitation() = runTest {
        val review = review(confirm = { error("No candidate should be shown") })
        val correct = tool(review = review).definition.executor
        assertTrue(correct.executeWithContext("""{"meeting_id":"meeting-1","transcript":"fake"}""", noInvoke, context).isError)
        assertTrue(tool(read = { meeting.copy(id = "other") }, review = review).definition.executor
            .executeWithContext(args, noInvoke, context).isError)
        val forged = MeetingActionsTool({ meeting }, true, true, { error("cloud") },
            { parse(it, listOf("todo"), "伪造引证") }, { review }, 1000).definition.executor
        assertTrue(forged.executeWithContext(args, noInvoke, context).isError)
    }

    private fun tool(read: suspend (String) -> MeetingView? = { meeting }, review: MeetingActionsTool.Review,
        kinds: List<String> = listOf("todo")) = MeetingActionsTool(read, true, true,
        { error("local must not ask to send recording") }, { parse(it, kinds) }, { review }, 1000)

    private fun review(confirm: suspend (String) -> Boolean,
        schedule: suspend (MeetingTranscriptSnapshot, MeetingActionCandidates, Int) -> Boolean = { _, _, _ -> error("No handoff") },
    ): MeetingActionsTool.Review = object : MeetingActionsTool.Review {
        override suspend fun isCurrent() = true
        override suspend fun confirm(details: String) = confirm.invoke(details)
        override suspend fun schedule(snapshot: MeetingTranscriptSnapshot, batch: MeetingActionCandidates, index: Int) =
            schedule.invoke(snapshot, batch, index)
    }

    private fun parse(snapshot: MeetingTranscriptSnapshot, kinds: List<String>, quote: String = meeting.transcript): MeetingActionCandidates {
        val candidates = kinds.joinToString(",") { kind ->
            """{"kind":"$kind","title":"交稿","assigneeText":"猜测","timeText":"周五前","uncertainties":[],"evidence":[{"startUtf16":0,"endUtf16":${meeting.transcript.length},"quote":"$quote"}]}"""
        }
        return MeetingActionResponseParser.parse("""{"version":1,"source":{"meetingId":"${snapshot.source.meetingId}","transcriptSha256":"${snapshot.source.transcriptSha256}"},"candidates":[$candidates]}""", snapshot)
    }
}
