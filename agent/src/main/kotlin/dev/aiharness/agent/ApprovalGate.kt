package dev.aiharness.agent

import dev.aiharness.core.engine.ToolArguments

/**
 * 审批门（计划书 §4.6，DSH fail-closed 三段式，02 分册 §3）。
 *
 * 工具分级：只读（search/read/calculator/datetime/library_search）自动放行；
 * 写类（doc_write/导出）与花钱类（搜索超预算）先 Ask 审批；**无答复通道 = 拒绝（fail-closed）**。
 * 审批只对该次调用生效；会话级「总是允许此工具」经 [alwaysAllowed] 可选。
 */
sealed interface PreToolDecision {
    data object Allow : PreToolDecision
    data class Deny(val reason: String, val timedOut: Boolean = false, val authorizationDenied: Boolean = timedOut) : PreToolDecision
    data class Ask(val reason: String) : PreToolDecision
}

/** 审批答复器（UI 审批卡片）。返回 true=允许，false=拒绝。缺省 null=无答复通道。 */
fun interface Approver {
    suspend fun approve(callId: String, toolName: String, argumentsJson: String): Boolean
}

fun interface BiometricApprover {
    suspend fun authenticate(callId: String, toolName: String, summary: String): Boolean
}

enum class ApprovalMode { MANUAL, AUTOMATIC, FULL }

class ApprovalGate(
    private val approver: Approver? = null,
    private val alwaysAllowed: Set<String> = emptySet(),
    private val mode: (() -> ApprovalMode)? = null,
    private val biometricApprover: BiometricApprover? = null,
) {
    /** 分级（不触答复器）：只读/会话级允许 → Allow；其余 → Ask。 */
    fun classify(tool: ToolDefinition): PreToolDecision = when {
        tool.requiresBiometric -> PreToolDecision.Ask("工具 ${tool.name} 需生物识别验证")
        tool.requiresConfirmation -> PreToolDecision.Ask("工具 ${tool.name} 需逐次确认")
        tool.isReadOnly -> PreToolDecision.Allow
        tool.name in alwaysAllowed -> PreToolDecision.Allow
        else -> PreToolDecision.Ask("写类/花钱类工具 ${tool.name} 需用户审批")
    }

    /** 最终裁决：Ask 走答复器；无答复器/拒绝 → Deny（fail-closed）。callId 用于审批卡片与事件关联。 */
    suspend fun decide(
        tool: ToolDefinition,
        argumentsJson: String,
        callId: String = "",
    ): PreToolDecision {
        val arguments = ToolArguments.normalize(argumentsJson)
        if (ToolArguments.objectOrNull(arguments) == null) {
            return PreToolDecision.Deny("工具参数必须是有效的 JSON 对象。无参数时使用 {}。")
        }
        val explicitLevel = tool.approvalLevel?.invoke(arguments)
        val level = explicitLevel ?: if (tool.isReadOnly) 0 else 1
        val decision = if (tool.requiresConfirmation) PreToolDecision.Ask("逐次确认") else when (mode?.invoke()) {
            ApprovalMode.FULL -> PreToolDecision.Allow
            ApprovalMode.MANUAL -> PreToolDecision.Ask("全部手动：逐次确认")
            ApprovalMode.AUTOMATIC -> {
                if (level < 2 && tool.name != "request_approval") PreToolDecision.Allow
                else PreToolDecision.Ask("高风险操作需确认")
            }
            null -> if ((explicitLevel ?: 0) > 0) PreToolDecision.Ask("目标操作需分级审批") else classify(tool.copy(requiresBiometric = false))
        }
        val summary by lazy { tool.approvalSummary?.invoke(arguments) ?: arguments }
        val standardDecision = when (val c = decision) {
            is PreToolDecision.Allow -> c
            is PreToolDecision.Deny -> c
            is PreToolDecision.Ask -> {
                val a = approver ?: return PreToolDecision.Deny("无审批答复通道，fail-closed 拒绝 ${tool.name}")
                // One confirmation at every level; repeated prompts only train people to tap through.
                val allowed = kotlinx.coroutines.withTimeoutOrNull(120_000) {
                    a.approve(callId, tool.name, "L$level\n$summary")
                }
                when (allowed) {
                    true -> PreToolDecision.Allow
                    false -> PreToolDecision.Deny("用户拒绝 ${tool.name}", authorizationDenied = true)
                    null -> PreToolDecision.Deny("120秒审批超时 ${tool.name}", timedOut = true)
                }
            }
        }
        if (standardDecision != PreToolDecision.Allow || !tool.requiresBiometric) return standardDecision
        val verifier = biometricApprover ?: return PreToolDecision.Deny("无生物识别答复通道")
        val authenticated = try {
            kotlinx.coroutines.withTimeoutOrNull(120_000) { verifier.authenticate(callId, tool.name, summary) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        return when (authenticated) {
            true -> PreToolDecision.Allow
            false -> PreToolDecision.Deny("生物识别已取消、不可用或未通过", authorizationDenied = true)
            null -> PreToolDecision.Deny("120秒生物识别超时", timedOut = true)
        }
    }
}