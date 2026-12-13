package dev.aiharness.core.engine

/**
 * 统一流事件（开发计划书 §3.3，直译 DSH StreamChunk）。
 *
 * 事件顺序约定：
 *   BlockStart → (TextDelta | ReasoningDelta | ToolCallDelta)* → BlockEnd
 *   → [Usage] → Finish
 * 任何时刻都可能出现 Error；Error 之后流必须终止（可能伴随 Finish(ERROR)）。
 * 取消：流被 cancel 时实现方应尽快停止产出并释放资源，
 * 正常路径下以 Finish(CANCELLED) 收尾。
 */
sealed interface StreamChunk {

    /** 第 [index] 个内容块开始。index 从 0 起，按出现顺序递增。 */
    data class BlockStart(val index: Int, val type: BlockType) : StreamChunk

    /** 正文增量。 */
    data class TextDelta(val index: Int, val text: String) : StreamChunk

    /** 思考过程增量（thinking 模型 / 云端 reasoning）。 */
    data class ReasoningDelta(val index: Int, val text: String) : StreamChunk

    /** 工具调用增量：name 只在首个分片非空，argsDelta 逐段拼 JSON。 */
    data class ToolCallDelta(
        val index: Int,
        val id: String,
        val name: String?,
        val argsDelta: String,
    ) : StreamChunk

    /** 内容块结束，携带聚合后的完整块。 */
    data class BlockEnd(val index: Int, val block: ContentBlock) : StreamChunk

    /** token 用量（input/output/cacheRead/cacheWrite/reasoning 互斥计数）。 */
    data class Usage(val usage: TokenUsage) : StreamChunk

    data class Finish(val reason: FinishReason) : StreamChunk

    /** 归一化错误。 */
    data class Error(val failure: LlmFailure) : StreamChunk
}