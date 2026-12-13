package dev.aiharness.engine.local

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.TokenUsage

/**
 * 把端侧 token 回调组装成统一流事件（计划书 §3.3 契约）。
 *
 * 纯逻辑、无 Android 依赖：LocalCompletionEngine 在 callbackFlow 里驱动它，
 * JVM 单测直接喂 token 序列验证事件顺序。
 *
 * 事件顺序：BlockStart(0,TEXT) → TextDelta / ReasoningDelta* → BlockEnd → Usage → Finish。
 * `` 内的 token 归入 ReasoningDelta，正文归入 TextDelta（两种块共用 index 0，UI 分栏展示）。
 *
 * ## stop 序列：必须「扣留半个标记」
 *
 * native 侧不感知 stop 序列，token 是任意切分的，所以停止标记几乎总是跨 token
 * 到达（例如 "<|end|>" 被切成 "<|e" + "nd|>"）。因此：
 *
 * 1. **不能一到就发**：累计文本的尾部若是某个 stop 序列的**真前缀**，先扣住不发，
 *    等下一个 token 判定它到底是不是停止标记。否则 UI 会先看到 "<|e" 再被撤掉。
 * 2. **命中即截断**：在完整累计文本上找最早出现的 stop 序列，只发它之前的部分，
 *    置 [stopRequested]，由引擎层 nativeCancel 收尾并以 STOP 结束。
 * 3. **收尾冲刷**：生成结束时若扣住的尾巴最终不是停止标记，作为最后一个 TextDelta
 *    补发，保证 UI 文本与 BlockEnd 携带的聚合文本逐字一致。
 *
 * 无 stop 序列时走快路径：逐 token 直接发，零扣留、零额外扫描。
 */
class ChunkAssembler(
    private val stopSequences: List<String> = emptyList(),
) : LocalStreamAssembler {
    private var started = false
    private var finished = false

    /** 收到的全部原始文本（含尚未发出/已被截掉的部分）。 */
    private val raw = StringBuilder()

    /** 已作为 TextDelta 发出的字符数（raw 的前缀长度）。 */
    private var emitted = 0

    /** 命中 stop 序列时的截断位置；-1 = 未命中。 */
    private var cutAt = -1

    private val activeStops: List<String> = stopSequences.filter { it.isNotEmpty() }
    private val maxStopLen: Int = activeStops.maxOfOrNull { it.length } ?: 0
    private val think = ThinkTagSplitter()

    /** 命中 stop 序列后置 true；引擎层应取消 native 生成并以 STOP 收尾。 */
    override var stopRequested: Boolean = false
        private set

    /**
     * 已发出的可见文本（= 所有 TextDelta 拼接；stop 序列本身不含在内）。
     * 生成中它等于「UI 已经看到的文本」，扣留中的尾巴不计入；
     * finish() 之后等于 BlockEnd 携带的聚合文本。
     */
    val text: String
        get() = raw.substring(0, emitted)

    override fun start(): List<StreamChunk> {
        check(!started) { "ChunkAssembler 已启动" }
        started = true
        return listOf(StreamChunk.BlockStart(0, BlockType.TEXT))
    }

    override fun onToken(piece: String): List<StreamChunk> {
        check(started && !finished) { "ChunkAssembler 状态非法：started=$started finished=$finished" }
        if (piece.isEmpty() || stopRequested) return emptyList()
        raw.append(piece)

        if (activeStops.isEmpty()) {
            emitted = raw.length
            return think.feed(piece)
        }

        // 最早出现的 stop 序列优先（多个标记同时命中时取位置最小的）。
        var cut = -1
        for (s in activeStops) {
            val idx = raw.indexOf(s)
            if (idx >= 0 && (cut < 0 || idx < cut)) cut = idx
        }
        if (cut >= 0) {
            cutAt = cut
            stopRequested = true
            return emitUpTo(cut)
        }

        // 未命中：扣留「尾部是某个 stop 真前缀」的那一段。
        val safeLen = raw.length - heldBackSuffixLen()
        return emitUpTo(safeLen)
    }

    /** 正常收尾（含取消/长度上限）。重复调用返回空。 */
    override fun finish(reason: FinishReason, promptTokens: Int, generatedTokens: Int): List<StreamChunk> {
        if (finished) return emptyList()
        finished = true
        val out = ArrayList<StreamChunk>(4)
        // 冲刷扣留的尾巴（未命中 stop 时它就是正文的一部分）。
        out += emitUpTo(if (cutAt >= 0) cutAt else raw.length)
        out += think.flush()
        out += StreamChunk.BlockEnd(0, ContentBlock.Text(think.visibleText))
        out += StreamChunk.Usage(TokenUsage(inputTokens = promptTokens, outputTokens = generatedTokens))
        out += StreamChunk.Finish(reason)
        return out
    }

    /** 错误收尾：Error + Finish(ERROR)。重复调用返回空。 */
    override fun error(failure: LlmFailure): List<StreamChunk> {
        if (finished) return emptyList()
        finished = true
        return listOf(
            StreamChunk.Error(failure),
            StreamChunk.Finish(FinishReason.ERROR),
        )
    }

    /** 发出 raw[emitted, end)；end ≤ emitted 时不发（可能命中点落在已发文本里）。 */
    private fun emitUpTo(end: Int): List<StreamChunk> {
        if (end <= emitted) return emptyList()
        val piece = raw.substring(emitted, end)
        emitted = end
        return think.feed(piece)
    }

    /**
     * raw 尾部最长有多少字符是某个 stop 序列的**真前缀**（需要扣留）。
     * 只看最后 maxStopLen-1 个字符：更长的前缀必然已构成完整匹配，上面已处理。
     */
    private fun heldBackSuffixLen(): Int {
        if (maxStopLen <= 1) return 0
        val limit = minOf(maxStopLen - 1, raw.length)
        for (k in limit downTo 1) {
            val start = raw.length - k
            for (s in activeStops) {
                if (s.length <= k) continue
                var match = true
                for (i in 0 until k) {
                    if (raw[start + i] != s[i]) {
                        match = false
                        break
                    }
                }
                if (match) return k
            }
        }
        return 0
    }
}