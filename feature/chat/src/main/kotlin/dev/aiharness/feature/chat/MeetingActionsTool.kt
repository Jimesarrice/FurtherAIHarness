package dev.aiharness.feature.chat

import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolInvoker
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.TodoToolNames
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.feature.workspace.MeetingTodoCandidateId
import dev.aiharness.feature.workspace.MeetingTodoEditor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val MEETING_EXTRACT_ACTIONS = "meeting_extract_actions"

internal class MeetingActionsTool(
    private val read: suspend (String) -> MeetingView?,
    private val local: Boolean,
    private val todoEnabled: Boolean,
    private val authorize: suspend () -> Boolean,
    private val extract: suspend (MeetingTranscriptSnapshot) -> MeetingActionCandidates,
    private val openReview: suspend (ToolExecutionContext) -> Review?,
    private val maxChars: Int,
) {
    internal interface Review {
        suspend fun isCurrent(): Boolean
        suspend fun confirm(details: String): Boolean
        suspend fun schedule(snapshot: MeetingTranscriptSnapshot, batch: MeetingActionCandidates, index: Int): Boolean
    }

    val definition = ToolDefinition(
        schema = ToolSchema(MEETING_EXTRACT_ACTIONS,
            "从指定会议的原转写生成行动项候选；逐条核对来源和引证。待办仅在已开放待办工具的端侧会话中可创建，另经 todo_create 审批；日程需手动补全，再打开系统日历编辑器，不直接写日历。",
            MEETING_SELECTION_SCHEMA),
        isReadOnly = false,
        approvalLevel = { 1 },
        requiresConfirmation = true,
        approvalSummary = { raw -> "读取此会议的原转写以提取行动项：${requireNotNull(selectedMeetingId(raw))}" },
        nestedTodoTools = if (todoEnabled) setOf(TodoToolNames.CREATE) else emptySet(),
        executor = object : ToolExecutor {
            override suspend fun execute(argumentsJson: String) = fail("行动项需要前台聊天确认")
            override suspend fun executeWithContext(argumentsJson: String, invoker: ToolInvoker, context: ToolExecutionContext) =
                review(argumentsJson, invoker, context)
        },
    )

    private suspend fun review(raw: String, invoker: ToolInvoker, context: ToolExecutionContext): ToolResult {
        val id = selectedMeetingId(raw) ?: return fail("会议参数无效")
        val review = openReview(context) ?: return fail("聊天页面或确认已失效")
        if (!review.isCurrent()) return fail("聊天页面或确认已失效")
        val meeting = read(id)?.takeIf { it.id == id } ?: return fail("找不到此会议")
        if (meeting.transcript.isBlank() || meeting.transcript.trim() == "[]") return receipt("未记录会议转写；没有候选。")
        if (meeting.transcript.length > maxChars) return fail("原转写超出本轮模型处理上限，未截断或发送")
        val snapshot = MeetingTranscriptSnapshot.capture(meeting)
        suspend fun isCurrent(): Boolean {
            if (!review.isCurrent()) return false
            val current = read(id)?.takeIf { it.id == id } ?: return false
            currentCoroutineContext().ensureActive()
            return review.isCurrent() && current.transcript == snapshot.transcript
        }
        if (!local && !authorize()) return fail("录音来源未经出云授权")
        if (!isCurrent()) return fail("会议来源已变化或确认已失效")
        val batch = try {
            extract(snapshot).also { it.requireMatchingSnapshot(snapshot) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return fail("行动项生成失败或原文引证无法验证")
        }
        if (!isCurrent()) return fail("会议来源已变化或确认已失效")
        if (batch.candidates.isEmpty()) return receipt("没有候选。")
        val results = mutableListOf<String>()
        for ((index, candidate) in batch.candidates.withIndex()) {
            if (!isCurrent()) {
                results += "剩余候选已失效，未执行。"
                break
            }
            val todo = candidate.kind == MeetingActionKind.TODO
            // A proposed owner/time must occur in the cited words before displaying or retaining it.
            val safe = candidate.copy(
                assigneeText = candidate.assigneeText?.takeIf { value -> candidate.evidence.any { value in it.quote } },
                timeText = candidate.timeText?.takeIf { value -> candidate.evidence.any { value in it.quote } },
            )
            val details = buildString {
                appendLine("会议：${meeting.title}（$id）")
                appendLine("候选 ${index + 1}/${batch.candidates.size} · ${if (todo) "待办" else "日程"}：${safe.title}")
                appendLine("原文负责人：${safe.assigneeText ?: "未记录"}；原文时间：${safe.timeText ?: "未记录"}")
                safe.uncertainties.forEach { appendLine("待确认：$it") }
                safe.evidence.forEach { appendLine("引证 [${it.startUtf16}, ${it.endUtf16})：${it.quote}") }
                append(if (todo && !todoEnabled) "本轮不能创建待办。" else if (todo) "允许后仍需单独确认待办写入。" else "允许后手动填写时间，再确认打开系统日历编辑器。")
            }
            val accepted = withTimeoutOrNull(120_000) { review.confirm(details) }
            if (accepted == null) {
                results += "候选 ${index + 1} 确认超时，剩余候选作废。"
                break
            }
            if (!accepted || !isCurrent()) {
                results += "候选 ${index + 1} 未确认或已失效。"
                continue
            }
            if (todo && !todoEnabled) {
                results += "候选 ${index + 1} 未创建：本轮未开放待办工具。"
            } else if (todo) {
                val draft = MeetingTodoEditor(MeetingTodoCandidateId(0, batch.source, index), safe).finalDetails()
                val args = buildJsonObject {
                    put("title", draft.title)
                    if (draft.note.isNotBlank()) put("note", draft.note)
                }.toString()
                val result = invoker.invokeGuarded(TodoToolNames.CREATE, args, ::isCurrent)
                if (result.isError) {
                    results += "候选 ${index + 1} 未获创建回执，请到待办页核对；不会重试。"
                    break
                }
                results += "候选 ${index + 1} 已创建待办。"
            } else {
                // The existing editor requires user-provided date, zone and offsets; never infer them.
                val safeBatch = batch.copy(candidates = batch.candidates.mapIndexed { i, item -> if (i == index) safe else item })
                val opened = withTimeoutOrNull(120_000) { review.schedule(snapshot, safeBatch, index) }
                results += "候选 ${index + 1}：" + if (opened == true) "已交接系统日历编辑器，未确认保存。" else "未确认交接；不会重试。"
                if (opened != true) break
            }
        }
        return receipt(results.joinToString("\n"))
    }

    private fun fail(message: String) = ToolResult(message, isError = true, awaitUser = true)
    // Receipts contain statuses only. Quotes, titles and owner/time remain in ephemeral review UI.
    private fun receipt(message: String) = ToolResult(message, awaitUser = true)
}

internal class ChatMeetingScheduleReview(
    val snapshot: MeetingTranscriptSnapshot,
    val batch: MeetingActionCandidates,
    val index: Int,
    val readExact: suspend (String) -> MeetingView?,
    val handoff: dev.aiharness.feature.workspace.MeetingScheduleCalendarHandoff,
    val finish: (Boolean) -> Unit,
)
