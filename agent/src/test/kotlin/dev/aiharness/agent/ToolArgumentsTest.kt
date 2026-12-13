package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ToolArgumentsTest {
    @Test fun absenceNormalizesForBothApprovalAndExecution() = runTest {
        val tool = ToolDefinition(
            schema = ToolSchema("status", "Read status", """{"type":"object"}"""),
            isReadOnly = true,
            executor = ToolExecutor { ToolResult(it) },
            approvalLevel = { arguments ->
                assertEquals("{}", arguments)
                0
            },
        )
        val registered = ToolRegistry(listOf(tool)).all().single()
        for (raw in listOf("", " \r\n\t", "null", "  null  ", "{}")) {
            assertIs<PreToolDecision.Allow>(ApprovalGate().decide(registered, raw))
            assertEquals("{}", registered.executor.execute(raw).content)
        }
    }

    @Test fun invalidArgumentsNeverReachApprovalCallbacksOrAnExecutor() = runTest {
        val tool = ToolDefinition(
            schema = ToolSchema("status", "Read status", """{"type":"object"}"""),
            isReadOnly = true,
            executor = ToolExecutor { error("Unexpected execution") },
            approvalLevel = { error("Unexpected approval callback") },
        )
        val registered = ToolRegistry(listOf(tool)).all().single()
        val full = ApprovalGate(mode = { ApprovalMode.FULL })
        for (raw in listOf("{", "[]", "true", "\"null\"", "{} garbage")) {
            assertIs<PreToolDecision.Deny>(full.decide(registered, raw))
            assertTrue(registered.executor.execute(raw).isError)
        }
    }
}
