package dev.aiharness.feature.chat

import dev.aiharness.agent.ApprovalGate
import dev.aiharness.agent.ApprovalMode
import dev.aiharness.agent.PreToolDecision
import dev.aiharness.core.workspace.MeetingView
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MeetingSummaryToolTest {
    private val args = """{"meeting_id":"meeting-123"}"""
    private val meeting = MeetingView("meeting-123", "规划", "[00:01] 更新清单。", "")

    @Test fun localUsesSharedRulesAndMarksMissingSections() = runTest {
        val tool = MeetingSummaryTool({ meeting }, true, { error("local must not ask for cloud consent") }, { prompt ->
            assertTrue(prompt.contains("不得补造"))
            assertTrue(prompt.contains("负责人"))
            assertTrue(prompt.endsWith(meeting.transcript))
            "## 议题\n- 更新清单；原音频时间戳：[00:01]"
        }, 1000).definition
        assertEquals(MEETING_SUMMARIZE, tool.name)
        assertTrue(tool.schema.description.isNotBlank())
        assertTrue(tool.schema.parametersJson.contains("\"additionalProperties\":false"))
        assertEquals(1, tool.approvalLevel!!.invoke(args))
        assertTrue(ApprovalGate(mode = { ApprovalMode.FULL }).decide(tool, args) is PreToolDecision.Deny)
        val result = tool.executor.execute(args)
        assertFalse(result.isError)
        assertTrue(result.content.contains("## 待办\n- 未记录"))
        assertTrue(result.content.contains("## 分歧与风险\n- 未记录"))
        assertEquals(recordingSource, result.localSources)
    }

    @Test fun cloudGateRunsBeforeGenerationAndDenialStopsIt() = runTest {
        for (allow in listOf(false, true)) {
            val order = mutableListOf<String>()
            val tool = MeetingSummaryTool({ meeting }, false, { source ->
                assertEquals(recordingSource, source); order += "approval"; allow
            }, { order += "generation"; "## 议题\n- 规划" }, 1000).definition
            assertEquals(!allow, tool.executor.execute(args).isError)
            assertEquals(if (allow) listOf("approval", "generation") else listOf("approval"), order)
        }
    }

    @Test fun staleOrIndirectSelectionAndExtraFieldsNeverReachModel() = runTest {
        var reads = 0
        val tool = MeetingSummaryTool({
            when (++reads) {
                1 -> meeting.copy(id = "other")
                2 -> meeting
                else -> meeting.copy(transcript = "编辑后")
            }
        }, true, { error("cloud") }, { error("generation") }, 1000).definition
        assertTrue(tool.executor.execute("""{"meeting_id":"meeting-123","transcript":"伪造"}""").isError)
        assertEquals(0, reads)
        assertTrue(tool.executor.execute(args).isError)
        assertTrue(tool.executor.execute(args).isError)
        assertEquals(3, reads)
    }
}
