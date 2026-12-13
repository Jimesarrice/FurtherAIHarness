package dev.aiharness.core.context

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.Role
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 上下文压缩（计划书 §4.4、07 分册 §2.2、02 分册 §4 DSH compaction 参数）。
 *
 * 本模块提供**纯决策逻辑**（免费剪枝 + 摘要选段 + 触发判定 + 指令模板）；
 * 真正的 LLM 摘要调用、spill 落盘、原始消息 Room 持久化属 agent 循环层（M2），不在此。
 *
 * 分层（超预算处理顺序，07 分册 §1.2）：
 * 1. **免费剪枝**（无模型调用）：工具结果 >8192 字符 → 头 4096 + 尾 1024 + 中段占位；
 * 2. **摘要压缩**：历史 > 阈值触发，从尾保留 retainTokens，选段**绝不拆散 tool-call/result 对**，跳过 system 头；
 * 3. 摘要指令作为回放对话后**最后一条 user 消息**（复用前缀缓存），8 段固定模板。
 */

/** 免费剪枝：超长工具结果头尾保留 + 中段占位（DSH compaction-tool-result-pruner 同款参数）。 */
object ToolResultPruner {
    const val THRESHOLD_CHARS = 8192
    const val HEAD_CHARS = 4096
    const val TAIL_CHARS = 1024
    const val PLACEHOLDER = "\n[... tool result middle pruned ...]\n"

    fun isPrunable(content: String, thresholdChars: Int = THRESHOLD_CHARS): Boolean =
        content.length > thresholdChars

    /** ≤阈值原样返回；>阈值 → 头 head + 占位 + 尾 tail。 */
    fun prune(
        content: String,
        thresholdChars: Int = THRESHOLD_CHARS,
        headChars: Int = HEAD_CHARS,
        tailChars: Int = TAIL_CHARS,
    ): String {
        if (content.length <= thresholdChars) return content
        return content.take(headChars) + PLACEHOLDER + content.takeLast(tailChars)
    }
}

/** DSH compaction 默认参数（02 分册 §4，可按 provider/model 覆盖）。 */
data class CompactionConfig(
    val thresholdRatio: Double = 0.8,
    val retainRatio: Double = 0.16,
    val headroomTokens: Long = 65536,
)

/**
 * 摘要选段结果。
 * @property systemHeadCount 保留的 system 头消息数（永不压缩）。
 * @property compactFrom/compactTo 待摘要范围 [from, to)（= system 头之后到保留尾部之前）。
 * @property retainFrom 保留尾部起始（含），到列表末尾原文保留。
 */
data class CompactionSelection(
    val systemHeadCount: Int,
    val compactFrom: Int,
    val compactTo: Int,
    val retainFrom: Int,
) {
    val hasCompactable: Boolean get() = compactTo > compactFrom

    fun compactable(messages: List<ChatMessage>): List<ChatMessage> =
        if (hasCompactable) messages.subList(compactFrom, compactTo) else emptyList()

    /** 保留的消息 = system 头 + 尾部原文（待摘要范围被遮蔽，原始消息仍存库可回看）。 */
    fun retained(messages: List<ChatMessage>): List<ChatMessage> =
        messages.subList(0, systemHeadCount) + messages.subList(retainFrom, messages.size)
}

class CompactionSelector(
    private val meter: TokenMeter,
    private val config: CompactionConfig = CompactionConfig(),
) {
    /**
     * 触发阈值（DSH）：floor(min(总预算×ratio, 总预算 − 预留输出 − headroom))，钳制 ≥0。
     * headroom 防贴近窗口上限触发（留呼吸空间）。
     */
    fun thresholdTokens(totalBudget: Long, reservedOutput: Long): Long {
        val byRatio = totalBudget * config.thresholdRatio
        val byHeadroom = (totalBudget - reservedOutput - config.headroomTokens).toDouble()
        return max(0L, floor(min(byRatio, byHeadroom)).toLong())
    }

    /** 保留尾部 token（DSH）：floor((总预算 − 预留输出) × retainRatio)，钳制 ≥0。 */
    fun retainTokens(totalBudget: Long, reservedOutput: Long): Long =
        max(0L, floor((totalBudget - reservedOutput) * config.retainRatio).toLong())

    /** 历史 token 超阈值即触发摘要压缩。 */
    fun shouldCompact(historyTokens: Long, thresholdTokens: Long): Boolean =
        historyTokens > thresholdTokens

    /**
     * 选段（DSH region.ts selectCompactableRange 同款）：
     * 跳过 system 头 → 从尾向前累加到 ≥retainTokens → 回退到 tool 对平衡点（绝不拆散 assistant tool-call / tool-result 对）。
     * 返回待摘要范围（最旧段）与保留尾部。历史不足保留额度时 hasCompactable=false。
     */
    fun select(messages: List<ChatMessage>, retainTokens: Long): CompactionSelection {
        // 1) system 头（leading SYSTEM 消息永不压缩）
        var systemHead = 0
        while (systemHead < messages.size && messages[systemHead].role == Role.SYSTEM) systemHead++
        if (systemHead >= messages.size) {
            return CompactionSelection(systemHead, systemHead, systemHead, systemHead)
        }

        // 2) 从尾向前累加到 ≥retainTokens
        var acc = 0L
        var start = messages.size
        for (i in messages.size - 1 downTo systemHead) {
            acc += meter.estimate(messages[i].content)
            start = i
            if (acc >= retainTokens) break
        }

        // 3) tool 对平衡回退：保留尾部若以 TOOL 开头，回退纳入其 ASSISTANT 调用者（及连续 TOOL），
        //    确保 tool-call/result 对不被切散。不下探到 system 头以下。
        while (start > systemHead && messages[start].role == Role.TOOL) start--

        // start 即保留尾部起；待摘要范围 = [systemHead, start)
        return CompactionSelection(
            systemHeadCount = systemHead,
            compactFrom = systemHead,
            compactTo = start,
            retainFrom = start,
        )
    }

    companion object {
        /**
         * 摘要指令（02 分册 §4 DSH COMPACTION_INSTRUCTION 的 **8 段固定骨架**，缺段写 (none)）。
         * 作为回放对话之后**最后一条 user 消息**注入（非独立 system）→ 复用供应商前缀 KV 缓存。
         * 要求保留精确路径/命令/错误串/签名，不得提及「被压缩」。
         */
        const val COMPACTION_INSTRUCTION: String =
            "Create a detailed summary of the conversation so far for continuing the work without losing context. " +
            "Capture the user's explicit requests and your previous actions, with technical accuracy and completeness. " +
            "Preserve exact file paths, commands, error strings, and function signatures verbatim. " +
            "Do NOT mention that this is a summary or that the conversation was compressed. " +
            "Use the following 8 sections in order; write (none) for any section with no content.\n\n" +
            "1. Primary Request and Intent: All of the user's explicit requests and intents, in detail.\n" +
            "2. Key Technical Concepts: Important technical concepts, technologies, and frameworks discussed.\n" +
            "3. Files and Code: Specific files and code sections examined, modified, or created, with full snippets where applicable and why each matters.\n" +
            "4. Errors and Fixes: Errors encountered and how they were fixed, including specific user feedback telling you to do something differently.\n" +
            "5. Pending Jobs: Tasks explicitly asked for that remain unfinished.\n" +
            "6. Current Work: Precisely what was being worked on immediately before this summary, with file names and code snippets.\n" +
            "7. Next Step: The next step directly in line with the user's explicit requests and the current work; include verbatim quotes showing where you left off. Do not start tangential requests.\n" +
            "8. Critical Context: Constraints, decisions, gotchas, and exact values (paths/commands/errors/signatures) essential to continue correctly."
    }
}