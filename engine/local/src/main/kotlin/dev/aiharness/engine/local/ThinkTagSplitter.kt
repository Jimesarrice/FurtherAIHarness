package dev.aiharness.engine.local

import dev.aiharness.core.engine.StreamChunk

/**
 * 把端侧模型输出中的思考段拆成 ReasoningDelta，正文仍走 TextDelta。
 *
 * 标签可能跨 token 到达，因此未匹配的尾部要先扣留；生成结束时再按当前模式冲刷。
 */
internal class ThinkTagSplitter {

    private val pending = StringBuilder()
    private var inThinking = false
    private val visible = StringBuilder()
    private val reasoning = StringBuilder()

    val visibleText: String
        get() = visible.toString()

    fun feed(text: String): List<StreamChunk> = buildList {
        feed(text, onOpen = {}) { add(it) }
    }

    /** Report openers in stream order, even for empty reasoning blocks. */
    fun feed(text: String, onOpen: () -> Unit, onChunk: (StreamChunk) -> Unit) {
        if (text.isEmpty()) return
        pending.append(text)
        var start = 0
        var cursor = 0
        while (cursor < pending.length) {
            val ch = pending[cursor]
            val tag = if (ch == '<' || (!inThinking && ch == ' ')) {
                val tags = if (inThinking) CLOSE_TAGS else OPEN_TAGS
                tags.firstOrNull { pending.startsWith(it, cursor) }
            } else null
            if (tag == null) {
                cursor++
                continue
            }
            emit(if (inThinking) Mode.REASONING else Mode.TEXT, start, cursor, onChunk)
            if (!inThinking) onOpen()
            inThinking = !inThinking
            cursor += tag.length
            start = cursor
        }
        val tags = if (inThinking) CLOSE_TAGS else OPEN_TAGS
        val safe = pending.length - heldBackSuffix(tags, start)
        emit(if (inThinking) Mode.REASONING else Mode.TEXT, start, safe, onChunk)
        // Scan and shift once per feed, not once for each tag in a large token.
        pending.delete(0, safe)
    }

    fun flush(): List<StreamChunk> {
        if (pending.isEmpty()) return emptyList()
        val out = ArrayList<StreamChunk>(1)
        emit(if (inThinking) Mode.REASONING else Mode.TEXT, 0, pending.length) { out += it }
        pending.clear()
        return out
    }

    private fun emit(mode: Mode, start: Int, end: Int, onChunk: (StreamChunk) -> Unit) {
        if (start == end) return
        val text = pending.substring(start, end)
        if (mode == Mode.REASONING) {
            reasoning.append(text)
            onChunk(StreamChunk.ReasoningDelta(0, text))
        } else {
            visible.append(text)
            onChunk(StreamChunk.TextDelta(0, text))
        }
    }

    private fun heldBackSuffix(tags: List<String>, start: Int): Int {
        if (start == pending.length) return 0
        if (pending.endsWith("<")) return 1
        val limit = minOf(tags.maxOf { it.length } - 1, pending.length - start)
        // "<|" 与停止序列/工具标记重叠，只有完整的 think 标记才参与分流。
        for (k in limit downTo 3) {
            val suffix = pending.substring(pending.length - k)
            if (tags.any { it.length > k && it.startsWith(suffix) }) return k
        }
        return 0
    }

    private enum class Mode { TEXT, REASONING }

    private companion object {
        val OPEN_TAGS = listOf(
            "<|begin_of_thought|>",
            "<|think|>",
            "<think>",
            "<thought>",
            " thinking",
        )
        val CLOSE_TAGS = listOf(
            "<|end_of_thought|>",
            "<|end_of_think|>",
            "</|think|>",
            "</think>",
            "</thought>",
        )
    }
}