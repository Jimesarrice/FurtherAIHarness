package dev.aiharness.feature.chat

import dev.aiharness.core.context.CompactionSelector
import dev.aiharness.core.context.TokenMeter
import dev.aiharness.core.context.ToolResultPruner
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.Role
import dev.aiharness.core.session.MessageProjection
import kotlinx.coroutines.CancellationException

/**
 * 长会话压缩（B16c；计划书 §4.4）。
 *
 * 顺序：免费剪枝（超长工具结果头尾保留）→ 选段摘要（tool 对不拆）→ 仍超预算则从最旧滑出。
 * 摘要优先用注入的 LLM summarizer（同模型、thinking off）；失败/为空时退化为确定性摘要。
 * 本类只处理「发给模型的历史」，不负责 Room 持久化/事件锁；原始消息仍在事件日志可回看。
 */
class HistoryCompactor(
    private val meter: TokenMeter = TokenMeter(),
    private val selector: CompactionSelector = CompactionSelector(meter),
) {

    fun interface Summarizer {
        suspend fun summarize(messages: List<ChatMessage>): String?
    }

    data class Result(
        val messages: List<ChatMessage>,
        val compacted: Boolean,
        val summary: String?,
    )

    suspend fun compact(
        messages: List<ChatMessage>,
        historyBudgetTokens: Long,
        summarizer: Summarizer?,
    ): Result {
        val pruned = messages.map { message ->
            if (message.role == Role.TOOL) {
                message.copy(content = ToolResultPruner.prune(message.content))
            } else {
                message
            }
        }
        var compacted = pruned != messages
        var current = pruned

        if (historyBudgetTokens <= 0) {
            val summary = summarize(current, summarizer)
            val lastUser = current.lastOrNull { it.role == Role.USER }
            current = buildList {
                add(summaryMessage(summary, pruned))
                lastUser?.let { add(it) }
            }
            return Result(current, true, summary)
        }
        if (meter.estimateMessages(current) <= historyBudgetTokens) {
            return Result(current, compacted, null)
        }

        val retain = (historyBudgetTokens / 2).coerceAtLeast(256L)
        var selection = selector.select(current, retain)
        if (!selection.hasCompactable) {
            // 历史本身不足 retainTokens（例如两条超大消息）：以 retain=0 强制保留最后一条，压缩其余。
            selection = selector.select(current, 0)
        }
        var summary: String? = null
        if (selection.hasCompactable) {
            val toCompact = selection.compactable(current)
            summary = summarize(toCompact, summarizer)
            val head = current.subList(0, selection.systemHeadCount)
            val tail = current.subList(selection.retainFrom, current.size)
            current = head + summaryMessage(summary, toCompact) + tail
            compacted = true
        }

        current = fit(current, historyBudgetTokens)
        return Result(current, compacted, summary)
    }

    /**
     * 全量压缩：保留最后一条用户消息，摘要其余全部历史。
     * 用于「压缩结果要写回事件日志」的场景——摘要覆盖 maskThroughSeq 之前的所有事件，
     * 投影时不会丢尾部未摘要内容。
     */
    suspend fun compactAll(
        messages: List<ChatMessage>,
        summarizer: Summarizer?,
    ): Result {
        val lastUserIndex = messages.indexOfLast { it.role == Role.USER }
        val toCompact = if (lastUserIndex >= 0) messages.subList(0, lastUserIndex) else messages
        if (toCompact.isEmpty()) return Result(messages, false, null)
        val summary = summarize(toCompact, summarizer)
        val tail = if (lastUserIndex >= 0) messages.subList(lastUserIndex, messages.size) else emptyList()
        return Result(listOf(summaryMessage(summary, toCompact)) + tail, true, summary)
    }

    private suspend fun summarize(
        messages: List<ChatMessage>,
        summarizer: Summarizer?,
    ): String {
        val llm = try {
            summarizer?.summarize(messages)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (!llm.isNullOrBlank()) return llm
        return MessageProjection.deterministicSummary(messages)
    }

    private fun summaryMessage(summary: String, inputs: List<ChatMessage>): ChatMessage =
        ChatMessage(Role.USER, "[对话摘要]\n$summary", localSources = inputs.flatMapTo(linkedSetOf()) { it.localSources })

    /** 保留 system 头与摘要，从最旧滑出正文；永远保留最后一条用户消息，tool 对整体丢弃。 */
    private fun fit(messages: List<ChatMessage>, budget: Long): List<ChatMessage> {
        val head = messages.takeWhile { it.role == Role.SYSTEM }
        var rest = messages.drop(head.size)
        val summary = rest.firstOrNull()?.takeIf {
            it.role == Role.USER && it.content.startsWith("[对话摘要]")
        }
        if (summary != null) rest = rest.drop(1)
        var body = rest
        while (body.size > 1 && meter.estimateMessages(head + listOfNotNull(summary) + body) > budget) {
            val dropEnd = if (body[0].role == Role.ASSISTANT) {
                1 + body.asSequence().drop(1).takeWhile { it.role == Role.TOOL }.count()
            } else {
                1
            }
            body = body.drop(dropEnd)
        }
        return head + listOfNotNull(summary) + body
    }
}
