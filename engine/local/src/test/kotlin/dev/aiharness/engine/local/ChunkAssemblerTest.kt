package dev.aiharness.engine.local

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * token 回调 → 统一流事件。
 *
 * 重点覆盖 stop 序列跨 token 的情形：native 侧不感知 stop，标记几乎总是被切开
 * （"<|end|>" → "<|e" + "nd|>"）。历史实现在这里会抛 StringIndexOutOfBoundsException
 * 并把半个标记漏给 UI，本测试是那个缺陷的回归用例。
 */
class ChunkAssemblerTest {

    private fun deltas(events: List<StreamChunk>): List<String> =
        events.filterIsInstance<StreamChunk.TextDelta>().map { it.text }

    private fun run(
        tokens: List<String>,
        stops: List<String> = emptyList(),
        reason: FinishReason = FinishReason.STOP,
        promptTokens: Int = 10,
        generatedTokens: Int = tokens.size,
    ): Pair<List<StreamChunk>, ChunkAssembler> {
        val a = ChunkAssembler(stops)
        val all = ArrayList<StreamChunk>()
        all += a.start()
        for (t in tokens) all += a.onToken(t)
        all += a.finish(reason, promptTokens, generatedTokens)
        return all to a
    }

    // ── 基本事件顺序 ───────────────────────────────────────────────────────

    @Test
    fun eventOrder() {
        val (all, _) = run(listOf("你", "好"))
        assertEquals(
            listOf(
                StreamChunk.BlockStart(0, BlockType.TEXT),
                StreamChunk.TextDelta(0, "你"),
                StreamChunk.TextDelta(0, "好"),
                StreamChunk.BlockEnd(0, ContentBlock.Text("你好")),
                StreamChunk.Usage(dev.aiharness.core.engine.TokenUsage(inputTokens = 10, outputTokens = 2)),
                StreamChunk.Finish(FinishReason.STOP),
            ),
            all,
        )
    }

    @Test
    fun emptyTokensAreIgnored() {
        val a = ChunkAssembler()
        a.start()
        assertEquals(emptyList<StreamChunk>(), a.onToken(""))
        assertEquals(listOf(StreamChunk.TextDelta(0, "x")), a.onToken("x"))
    }

    @Test
    fun finishIsIdempotent() {
        val a = ChunkAssembler()
        a.start()
        a.onToken("x")
        assertEquals(3, a.finish(FinishReason.STOP, 1, 1).size)
        assertEquals(emptyList<StreamChunk>(), a.finish(FinishReason.STOP, 1, 1))
        assertEquals(emptyList<StreamChunk>(), a.error(LlmFailure(LlmErrorCode.INFERENCE, "late")))
    }

    @Test
    fun errorIsIdempotentAndTerminates() {
        val a = ChunkAssembler()
        a.start()
        a.onToken("x")
        val f = LlmFailure(LlmErrorCode.INFERENCE, "decode failed", rawStatus = 5)
        assertEquals(listOf(StreamChunk.Error(f), StreamChunk.Finish(FinishReason.ERROR)), a.error(f))
        assertEquals(emptyList<StreamChunk>(), a.error(f))
        assertEquals(emptyList<StreamChunk>(), a.finish(FinishReason.STOP, 1, 1))
    }

    @Test
    fun errorBeforeFinishWins() {
        val a = ChunkAssembler()
        a.start()
        a.error(LlmFailure(LlmErrorCode.OUT_OF_MEMORY, "oom"))
        assertEquals(emptyList<StreamChunk>(), a.finish(FinishReason.STOP, 0, 0))
    }

    @Test(expected = IllegalStateException::class)
    fun doubleStartThrows() {
        val a = ChunkAssembler()
        a.start()
        a.start()
    }

    @Test(expected = IllegalStateException::class)
    fun tokenBeforeStartThrows() {
        ChunkAssembler().onToken("x")
    }

    @Test(expected = IllegalStateException::class)
    fun tokenAfterFinishThrows() {
        val a = ChunkAssembler()
        a.start()
        a.finish(FinishReason.STOP, 0, 0)
        a.onToken("x")
    }

    @Test
    fun finishReasonsArePassedThrough() {
        for (r in listOf(FinishReason.LENGTH, FinishReason.CANCELLED, FinishReason.STOP)) {
            val (all, _) = run(listOf("a"), reason = r)
            assertEquals(StreamChunk.Finish(r), all.last())
        }
    }

    @Test
    fun usageCountsAreSeparate() {
        val (all, _) = run(listOf("a", "b"), promptTokens = 123, generatedTokens = 2)
        val u = all.filterIsInstance<StreamChunk.Usage>().single().usage
        assertEquals(123, u.inputTokens)
        assertEquals(2, u.outputTokens)
        assertEquals(0, u.reasoningTokens)
        assertEquals(0, u.cacheReadTokens)
        assertEquals(0, u.cacheWriteTokens)
        assertEquals(125, u.totalTokens)
    }

    // ── stop 序列 ──────────────────────────────────────────────────────────

    @Test
    fun stopWithinSingleToken() {
        val (all, a) = run(listOf("hello<|end|>world"), stops = listOf("<|end|>"))
        assertTrue(a.stopRequested)
        assertEquals(listOf("hello"), deltas(all))
        assertEquals(ContentBlock.Text("hello"), (all.first { it is StreamChunk.BlockEnd } as StreamChunk.BlockEnd).block)
    }

    @Test
    fun stopAcrossTokenBoundary_regression() {
        // 旧实现在这里抛 StringIndexOutOfBoundsException：
        // cutAt(5) < 已累积长度(8) → substring(8,5)。
        val (all, a) = run(listOf("hel", "lo<|e", "nd|>world"), stops = listOf("<|end|>"))
        assertTrue(a.stopRequested)
        // 增量按 token 边界切分（"hel" + "lo"），真正的性质是拼接等于可见文本，
        // 且不含任何停止标记碎片。
        assertEquals(listOf("hel", "lo"), deltas(all))
        assertEquals("hello", deltas(all).joinToString(""))
        assertEquals("hello", a.text)
        assertEquals(StreamChunk.Finish(FinishReason.STOP), all.last())
    }

    @Test
    fun stopSplitOneCharPerToken() {
        val tokens = "hi".map { it.toString() } + "<|end|>".map { it.toString() } + listOf("tail")
        val (all, a) = run(tokens, stops = listOf("<|end|>"))
        assertTrue(a.stopRequested)
        assertEquals(listOf("h", "i"), deltas(all))
        assertEquals("hi", a.text)
    }

    @Test
    fun partialStopThatNeverCompletesIsFlushed() {
        // 尾巴 "<|e" 最终不是停止标记 → 收尾时必须补发，UI 文本与聚合文本一致。
        val (all, a) = run(listOf("hello", "<|e"), stops = listOf("<|end|>"))
        assertFalse(a.stopRequested)
        assertEquals(listOf("hello", "<|e"), deltas(all))
        assertEquals("hello<|e", a.text)
        val end = all.first { it is StreamChunk.BlockEnd } as StreamChunk.BlockEnd
        assertEquals(ContentBlock.Text("hello<|e"), end.block)
    }

    @Test
    fun heldBackTailIsNotEmittedEarly() {
        val a = ChunkAssembler(listOf("<|end|>"))
        a.start()
        // "abc" 立即发出，尾部的 "<" 是标记真前缀 → 扣留。
        assertEquals(listOf(StreamChunk.TextDelta(0, "abc")), a.onToken("abc<"))
        assertEquals(emptyList<StreamChunk>(), a.onToken("|"))
        assertEquals(emptyList<StreamChunk>(), a.onToken("e"))
        assertEquals(emptyList<StreamChunk>(), a.onToken("nd"))
        assertFalse(a.stopRequested)
        assertEquals("abc", a.text)
        // 标记补齐 → 命中，扣留段整体丢弃，不再补发。
        assertEquals(emptyList<StreamChunk>(), a.onToken("|>"))
        assertTrue(a.stopRequested)
        assertEquals("abc", a.text)
        val tail = a.finish(FinishReason.STOP, 0, 0)
        assertEquals(emptyList<String>(), deltas(tail))
    }

    @Test
    fun holdBackReleasesWhenPrefixDiverges() {
        val a = ChunkAssembler(listOf("<|end|>"))
        a.start()
        // "<|x" 与 "<|end|>" 在第 3 个字符分叉 → 扣留解除，整段放出。
        assertEquals(listOf(StreamChunk.TextDelta(0, "<|x")), a.onToken("<|x"))
        assertFalse(a.stopRequested)
    }

    @Test
    fun multipleStopsEarliestWins() {
        val (all, a) = run(listOf("aaBBccDD"), stops = listOf("DD", "BB"))
        assertTrue(a.stopRequested)
        assertEquals(listOf("aa"), deltas(all))
        assertEquals("aa", a.text)
    }

    @Test
    fun multipleStopsAcrossTokens() {
        val (all, a) = run(listOf("aaB", "Bcc", "DD"), stops = listOf("DD", "BB"))
        assertTrue(a.stopRequested)
        assertEquals(listOf("aa"), deltas(all))
    }

    @Test
    fun emptyStopStringsAreIgnored() {
        val (all, a) = run(listOf("abc"), stops = listOf("", ""))
        assertFalse(a.stopRequested)
        assertEquals(listOf("abc"), deltas(all))
    }

    @Test
    fun tokensAfterStopAreDropped() {
        val a = ChunkAssembler(listOf("STOP"))
        a.start()
        a.onToken("xSTOP")
        assertTrue(a.stopRequested)
        assertEquals(emptyList<StreamChunk>(), a.onToken("yyy"))
        assertEquals("x", a.text)
    }

    @Test
    fun stopAtVeryBeginningEmitsNothing() {
        val (all, a) = run(listOf("<|end|>abc"), stops = listOf("<|end|>"))
        assertTrue(a.stopRequested)
        assertEquals(emptyList<String>(), deltas(all))
        assertEquals("", a.text)
        assertEquals(ContentBlock.Text(""), (all.first { it is StreamChunk.BlockEnd } as StreamChunk.BlockEnd).block)
    }

    @Test
    fun stopSequenceLongerThanOneTokenChunk() {
        val stop = "<|im_end|>"
        val (all, a) = run(listOf("答", "案<|im_", "end|>后续"), stops = listOf(stop))
        assertTrue(a.stopRequested)
        assertEquals(listOf("答", "案"), deltas(all))
        assertEquals("答案", deltas(all).joinToString(""))
        assertEquals("答案", a.text)
    }

    @Test
    fun utf8MultibytePiecesArePreserved() {
        // native 侧已按 UTF-8 边界切分，这里逐字验证不丢不重。
        val pieces = listOf("你", "好", "，", "世", "界", "🌍")
        val (all, a) = run(pieces)
        assertEquals(pieces, deltas(all))
        assertEquals("你好，世界🌍", a.text)
    }

    @Test
    fun noStopSequencesTakesFastPath() {
        // 无 stop 时即使文本里含 "<|" 也不扣留。
        val (all, a) = run(listOf("a<|", "b"))
        assertEquals(listOf("a<|", "b"), deltas(all))
        assertFalse(a.stopRequested)
    }

    @Test
    fun aggregatedTextAlwaysEqualsConcatenatedDeltas() {
        val cases = listOf(
            listOf("hello", "<|e") to listOf("<|end|>"),
            listOf("hel", "lo<|e", "nd|>x") to listOf("<|end|>"),
            listOf("a", "b", "c") to emptyList(),
            listOf("<|end|>") to listOf("<|end|>"),
            listOf("x<|en", "d", "|>y") to listOf("<|end|>"),
            listOf("no stop here") to listOf("STOP"),
        )
        for ((tokens, stops) in cases) {
            val (all, a) = run(tokens, stops)
            val joined = deltas(all).joinToString("")
            assertEquals("tokens=$tokens stops=$stops", a.text, joined)
            val end = all.first { it is StreamChunk.BlockEnd } as StreamChunk.BlockEnd
            assertEquals(a.text, (end.block as ContentBlock.Text).text)
        }
    }
}