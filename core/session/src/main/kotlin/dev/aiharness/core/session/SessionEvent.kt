package dev.aiharness.core.session

import dev.aiharness.core.engine.ToolCallRef
import dev.aiharness.core.engine.LocalContentSource

/**
 * 会话事件（计划书 §3.4，DSH 模式，append-only）。
 *
 * 事件本身不含 seq/timestamp，由 [EventStore] 包装为 [LoggedEvent]（落库时赋值）。
 * 对话事件（UserMessage/AssistantStep/ToolResult）经 [MessageProjection] 投影为模型可见消息；
 * 非对话事件（ModelSelection/ToolApproval/LlmRetry/TurnStart/TurnEnd/CompactionSummary）为元数据/锁，不直接产生模型消息。
 */
sealed interface SessionEvent {
    /** 用户消息；imagePaths 仅用于显示/端侧多模态，模型正文仍是 content。 */
    data class UserMessage(val content: String, val imagePaths: List<String> = emptyList(), val inboxId:String="", val media:List<dev.aiharness.core.engine.ChatMedia> = emptyList(), val localSources: Set<LocalContentSource> = emptySet(), val attachmentPaths: List<String> = emptyList()) : SessionEvent
    data class InboxPut(val input:PendingInput):SessionEvent
    data class InboxRemove(val id:String):SessionEvent
    /** Draft metadata only; never projected into model messages. Text stays in sessions.draft_text. */
    data class DraftSources(val revision: String, val localSources: Set<LocalContentSource> = emptySet()) : SessionEvent
    data class ForkOrigin(val parentSessionId:String,val throughMessage:Int):SessionEvent
    data class TaskBudget(val state: TaskBudgetState):SessionEvent

    /** 助手一步（含 text/reasoning/toolCalls，KV 友好：content 干净前言 + 结构化 toolCalls）。 */
    data class AssistantStep(
        val text: String,
        val reasoning: String = "",
        val toolCalls: List<ToolCallRef> = emptyList(),
        val displayParts: List<dev.aiharness.core.engine.AssistantDisplayPart> = emptyList(),
        val localSources: Set<LocalContentSource> = emptySet(),
        /** Host metadata: parent calls that may perform a nested TODO write. */
        val nestedTodoWriteCallIds: Set<String> = emptySet(),
    ) : SessionEvent

    /**
     * 历史分支点：编辑/重新生成时追加，投影丢弃 seq ≥ [fromSeq] 的对话消息。
     *
     * 事件日志本身仍然 append-only；后续 UserMessage 构成新分支，旧消息只被遮蔽不删除。
     */
    data class HistoryRewind(val fromSeq: Long) : SessionEvent

    /** 工具结果（含错误，回喂自纠）。 */
    data class ToolResult(
        val callId: String,
        val content: String,
        val isError: Boolean = false,
        val media: List<dev.aiharness.core.engine.ChatMedia> = emptyList(),
        val localSources: Set<LocalContentSource> = emptySet(),
        /** Local presentation metadata; deliberately not part of ChatMessage. */
        val changes: ChangePreview = ChangePreview.Empty,
        /** Host-owned task-list metadata; deliberately not part of ChatMessage. */
        val taskList: TaskListSnapshot? = null,
    ) : SessionEvent

    /** 工具审批决定（fail-closed 审批门留痕）。 */
    data class ToolApproval(val callId: String, val toolName: String, val approved: Boolean) : SessionEvent

    /** 模型选择。 */
    data class ModelSelection(val model: String) : SessionEvent

    /** 压缩摘要（log-only 锁）：遮蔽 seq ≤ maskThroughSeq 的旧消息，投影时以摘要替代。 */
    data class CompactionSummary(val summary: String, val maskThroughSeq: Long, val localSources: Set<LocalContentSource> = emptySet()) : SessionEvent

    /** LLM 重试意图（先写日志再等待，Doze/杀进程后可恢复，计划书 §4.2）。 */
    data class LlmRetry(val attempt: Int, val delayMs: Long, val reason: String) : SessionEvent

    /** Persisted model telemetry, never part of the model messages. */
    data class InferenceMeasured(val metrics:InferenceMetrics) : SessionEvent

    /** turn 开始。 */
    data class TurnStart(val turnId: String) : SessionEvent

    /** turn 结束。 */
    data class TurnEnd(val turnId: String, val reason: String) : SessionEvent
}

data class ChangeSegment(val label: String, val before: String, val after: String)

/** A bounded, local-only preview. The count includes segments omitted from the card. */
@ConsistentCopyVisibility
data class ChangePreview private constructor(val segments: List<ChangeSegment>, val total: Int) {
    class Builder {
        private val segments = mutableListOf<ChangeSegment>()
        private var total = 0

        fun add(label: String, before: String, after: String) {
            if (label.isBlank()) return
            total++
            if (segments.size < MAX_SEGMENTS) {
                segments += ChangeSegment(clip(label), clip(before), clip(after))
            }
        }

        /** Only a full list can carry a persisted overflow count. */
        fun build(savedTotal: Int? = null): ChangePreview = when {
            segments.isEmpty() -> Empty
            else -> ChangePreview(segments.toList(),
                if (segments.size == MAX_SEGMENTS) maxOf(total, savedTotal ?: 0) else total)
        }
    }

    companion object {
        const val MAX_SEGMENTS = 30
        private const val MAX_TEXT = 300
        val Empty = ChangePreview(emptyList(), 0)

        private fun clip(text: String): String {
            if (text.length <= MAX_TEXT) return text
            val end = MAX_TEXT - 1
            // Leave room for the ellipsis and do not split a surrogate pair.
            return text.take(if (text[end - 1].isHighSurrogate()) end - 1 else end) + "…"
        }
    }
}

/** 已落库事件（seq 单调递增 + 时间戳 + 会话 id）。 */
data class LoggedEvent(
    val seq: Long,
    val timestamp: Long,
    val sessionId: String,
    val event: SessionEvent,
)