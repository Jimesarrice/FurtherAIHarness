package dev.aiharness.automation

import dev.aiharness.agent.*
import dev.aiharness.core.engine.ToolArguments
import kotlinx.coroutines.CancellationException

internal data class DeferredStep(val tool: String, val arguments: String)
internal data class ScriptOutcome(val status: String, val error: String?, val drafts: List<DeferredStep>)

/** Restricted bridge: no ambient tool registry and no source data supplied to scripts. */
internal object AutomationScriptBridge {
    private val localReads = setOf("permission_status")
    val draftable = setOf("doc_write", "mail_send", "mail_reply", "media_generate")

    suspend fun run(script: ToolDefinition, args: String, lookup: (String) -> ToolDefinition?,
        denied: (String) -> Unit): ScriptOutcome {
        val gate = ApprovalGate()
        val drafts = mutableListOf<DeferredStep>()
        var blocked = false
        val result = script.executor.executeWithTools(args, ToolInvoker { name, raw ->
            val tool = lookup(name)
            val decision = if (tool != null && (name in localReads || name in draftable)) {
                gate.decide(if (name in draftable) tool.copy(requiresConfirmation = true) else tool, raw)
            } else PreToolDecision.Deny("未在自动化桥接白名单中")
            if (decision == PreToolDecision.Allow && name in localReads && tool != null) {
                tool.executor.execute(raw)
            } else {
                blocked = true
                denied(name)
                if (name in draftable && tool != null && raw.length <= 8192 && ToolArguments.objectOrNull(raw) != null) {
                    drafts += DeferredStep(name, raw)
                }
                ToolResult("AUTOMATION_BACKGROUND_DENIED", true)
            }
        })
        return when {
            blocked -> ScriptOutcome("SKIPPED", "BACKGROUND_APPROVAL_DENIED", drafts.toList())
            result.isError -> ScriptOutcome("FAILED", "SCRIPT_FAILED", emptyList())
            else -> ScriptOutcome("SUCCESS", null, emptyList())
        }
    }
}

/** Snapshot validation and existing gate; consume the one-shot token only after all approvals. */
internal suspend fun executeDraft(tool: ToolDefinition, args: String, gate: ApprovalGate, callId: String,
    claim: suspend () -> Boolean): ToolResult {
    val prepared = tool.prepareApproval?.invoke(args)
    var consumed = false
    try {
        val review = tool.copy(requiresConfirmation = true,
            approvalSummary = prepared?.let { snapshot -> { _ -> snapshot.summary } } ?: tool.approvalSummary)
        val result = gate.decide(review, args, callId)
        if (result != PreToolDecision.Allow) {
            tool.onDenied?.invoke(args, "AUTOMATION_DRAFT_DENIED")
            return ToolResult("AUTOMATION_DRAFT_DENIED", true)
        }
        if (!claim()) {
            tool.onDenied?.invoke(args, "AUTOMATION_DRAFT_EXPIRED")
            return ToolResult("AUTOMATION_DRAFT_EXPIRED", true)
        }
        consumed = true
        return if (prepared != null) prepared.execute() else tool.executor.execute(args)
    } catch (e: CancellationException) {
        tool.onDenied?.invoke(args, "AUTOMATION_DRAFT_CANCELLED")
        throw e
    } finally {
        if (!consumed) prepared?.declined?.invoke()
    }
}
