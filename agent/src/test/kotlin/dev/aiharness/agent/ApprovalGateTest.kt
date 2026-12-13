package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertIs

/** 审批门 fail-closed 三段式：只读放行 / 写类 Ask / 无答复器拒绝 / 会话级总是允许。 */
class ApprovalGateTest {

    private fun tool(name: String, readOnly: Boolean) = ToolDefinition(
        schema = ToolSchema(name, "desc", "{}"),
        isReadOnly = readOnly,
        executor = ToolExecutor { ToolResult("ok") },
    )

    @Test fun modesAreLiveAndApplyToReadWriteAndSensitiveTools()=runTest {
        var mode=ApprovalMode.MANUAL;var calls=0
        val gate=ApprovalGate(Approver{_,_,_->calls++;true},mode={mode})
        gate.decide(tool("read",true),"{}");kotlin.test.assertEquals(1,calls)
        mode=ApprovalMode.AUTOMATIC
        gate.decide(tool("write",false).copy(approvalLevel={1}),"{}");kotlin.test.assertEquals(1,calls)
        gate.decide(tool("delete",false).copy(approvalLevel={2}),"{}");kotlin.test.assertEquals(2,calls)
        gate.decide(tool("sensitive",true).copy(approvalLevel={3}),"{}");kotlin.test.assertEquals(3,calls)
        mode=ApprovalMode.FULL
        gate.decide(tool("sensitive",true).copy(approvalLevel={3}),"{}");kotlin.test.assertEquals(3,calls)
        mode=ApprovalMode.MANUAL
        kotlin.test.assertIs<PreToolDecision.Deny>(ApprovalGate(mode={mode}).decide(tool("read",true),"{}"))
    }

    @Test
    fun `biometrics append to ordinary modes only for opted in tools`() = runTest {
        val highRisk = tool("intent_send", false).copy(approvalLevel = { 2 }, requiresBiometric = true)
        for (mode in ApprovalMode.entries) {
            val steps = mutableListOf<String>()
            val gate = ApprovalGate(Approver { _, _, _ -> steps += "ordinary"; true }, mode = { mode },
                biometricApprover = BiometricApprover { id, _, _ -> steps += id; true })
            assertIs<PreToolDecision.Allow>(gate.decide(highRisk, "{}", "biometric"))
            val ordinary = if (mode == ApprovalMode.FULL) emptyList() else listOf("ordinary")
            kotlin.test.assertEquals(ordinary + "biometric", steps)
            steps.clear()
            assertIs<PreToolDecision.Allow>(gate.decide(highRisk.copy(requiresBiometric = false), "{}"))
            kotlin.test.assertEquals(ordinary, steps)
        }
    }

    @Test
    fun `missing failed and expired biometrics deny even in full mode`() = runTest {
        val highRisk = tool("trash_empty", false).copy(requiresBiometric = true)
        fun gate(verifier: BiometricApprover?) = ApprovalGate(mode = { ApprovalMode.FULL }, biometricApprover = verifier)
        assertIs<PreToolDecision.Deny>(gate(null).decide(highRisk, "{}"))
        assertIs<PreToolDecision.Deny>(gate(BiometricApprover { _, _, _ -> false }).decide(highRisk, "{}"))
        assertIs<PreToolDecision.Deny>(gate(BiometricApprover { _, _, _ -> error("unavailable") }).decide(highRisk, "{}"))
        val timeout = assertIs<PreToolDecision.Deny>(gate(BiometricApprover { _, _, _ -> kotlinx.coroutines.awaitCancellation() }).decide(highRisk, "{}"))
        kotlin.test.assertTrue(timeout.timedOut)
    }

    @Test
    fun readOnlyAutoAllow() = runTest {
        val gate = ApprovalGate() // 无答复器
        val t = tool("calculate", true)
        assertIs<PreToolDecision.Allow>(gate.classify(t))
        assertIs<PreToolDecision.Allow>(gate.decide(t, "{}"))
    }

    @Test
    fun writeNoApproverFailClosed() = runTest {
        val gate = ApprovalGate()
        val t = tool("doc_write", false)
        assertIs<PreToolDecision.Ask>(gate.classify(t))
        assertIs<PreToolDecision.Deny>(gate.decide(t, "{}"))
    }

    @Test
    fun writeApproverAllows() = runTest {
        val gate = ApprovalGate(approver = Approver { _, _, _ -> true })
        assertIs<PreToolDecision.Allow>(gate.decide(tool("doc_write", false), "{}"))
    }

    @Test
    fun writeApproverDenies() = runTest {
        val gate = ApprovalGate(approver = Approver { _, _, _ -> false })
        assertIs<PreToolDecision.Deny>(gate.decide(tool("doc_write", false), "{}"))
    }

    @Test
    fun levelTwoAsksExactlyOnce() = runTest {
        var calls = 0
        val gate = ApprovalGate(Approver { _, _, _ -> ++calls; true }, setOf("upload"))
        val t = tool("upload", true).copy(approvalLevel = { 2 })
        assertIs<PreToolDecision.Allow>(gate.decide(t, "{}"))
        kotlin.test.assertEquals(1, calls)
        val refusing = ApprovalGate(Approver { _, _, _ -> false }, setOf("upload"))
        assertIs<PreToolDecision.Deny>(refusing.decide(t, "{}"))
    }

    @Test
    fun timeoutDeniesWithoutExecuting() = runTest {
        val gate = ApprovalGate(Approver { _, _, _ -> kotlinx.coroutines.awaitCancellation() })
        val denied = assertIs<PreToolDecision.Deny>(gate.decide(tool("file_delete", false).copy(approvalLevel = { 2 }), "{}"))
        kotlin.test.assertTrue(denied.timedOut)
        kotlin.test.assertEquals(120_000, testScheduler.currentTime)
    }

    @Test
    fun alwaysAllowedBypassesApproval() = runTest {
        val gate = ApprovalGate(alwaysAllowed = setOf("doc_write"))
        assertIs<PreToolDecision.Allow>(gate.classify(tool("doc_write", false)))
        assertIs<PreToolDecision.Allow>(gate.decide(tool("doc_write", false), "{}"))
    }
}