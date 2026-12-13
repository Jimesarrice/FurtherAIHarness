package dev.aiharness.core.engine

/** Applied only by device engines. Rebuilds final blocks from exactly the emitted prefix. */
class LocalRepetitionFilter {
    private val textGuard = SentenceRepetitionGuard()
    private val thoughtGuard = SentenceRepetitionGuard()
    private val open = linkedMapOf<Int, Pair<BlockType, StringBuilder>>()
    var stopped = false
        private set
    private var closed = false

    fun accept(chunk: StreamChunk): List<StreamChunk> {
        if (closed) return emptyList()
        val result = when (chunk) {
            is StreamChunk.BlockStart -> {
                if (chunk.type == BlockType.TEXT || chunk.type == BlockType.REASONING)
                    open[chunk.index] = chunk.type to StringBuilder()
                listOf(chunk)
            }
            is StreamChunk.TextDelta -> {
                val prefix = prefix(chunk.text, textGuard)
                open.getOrPut(chunk.index) { BlockType.TEXT to StringBuilder() }.second.append(prefix)
                listOf(chunk.copy(text = prefix))
            }
            is StreamChunk.ReasoningDelta -> {
                val prefix = prefix(chunk.text, thoughtGuard)
                open.getOrPut(chunk.index) { BlockType.REASONING to StringBuilder() }.second.append(prefix)
                listOf(chunk.copy(text = prefix))
            }
            is StreamChunk.BlockEnd -> {
                val accumulated = open.remove(chunk.index)
                listOf(if (accumulated == null) chunk else chunk.copy(block = block(accumulated)))
            }
            else -> listOf(chunk)
        }
        if (!stopped) return result
        closed = true
        val ending = open.map { (index, value) -> StreamChunk.BlockEnd(index, block(value)) }
        open.clear()
        return result + ending + StreamChunk.Finish(FinishReason.STOP)
    }

    private fun prefix(piece: String, guard: SentenceRepetitionGuard): String {
        val out = StringBuilder()
        for (c in piece) {
            if (guard.stopped) break
            out.append(c)
            guard.feed(c.toString())
        }
        if (guard.stopped) stopped = true
        return out.toString()
    }
    private fun block(pair: Pair<BlockType, StringBuilder>): ContentBlock =
        if (pair.first == BlockType.REASONING) ContentBlock.Reasoning(pair.second.toString())
        else ContentBlock.Text(pair.second.toString())
}
