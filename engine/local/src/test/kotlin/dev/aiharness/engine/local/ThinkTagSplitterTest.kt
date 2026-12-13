package dev.aiharness.engine.local

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThinkTagSplitterTest {

    private fun run(tokens: List<String>): Pair<List<StreamChunk>, ThinkTagSplitter> {
        val splitter = ThinkTagSplitter()
        val out = ArrayList<StreamChunk>()
        for (token in tokens) out += splitter.feed(token)
        out += splitter.flush()
        return out to splitter
    }

    private fun reasoning(events: List<StreamChunk>) =
        events.filterIsInstance<StreamChunk.ReasoningDelta>().joinToString("") { it.text }

    private fun text(events: List<StreamChunk>) =
        events.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }

    @Test
    fun `think block is routed to reasoning`() {
        val (events, splitter) = run(listOf("<think>先想", "一想", "理由", "</think>再回答"))
        assertEquals("先想一想理由", reasoning(events))
        assertEquals("再回答", text(events))
        assertEquals("再回答", splitter.visibleText)
    }

    @Test
    fun `tags split across tokens are not leaked`() {
        val (events, _) = run(listOf("<thi", "nk>内", "部</thi", "nk>外"))
        assertEquals("内部", reasoning(events))
        assertEquals("外", text(events))
        assertTrue(events.none { it is StreamChunk.TextDelta && it.text.contains("thi") })
    }

    @Test
    fun `unmatched opening tag is flushed as text`() {
        val (events, _) = run(listOf("abc<thi"))
        assertEquals("abc<thi", text(events))
        assertEquals("", reasoning(events))
    }

    @Test
    fun `unclosed think is flushed at finish`() {
        val splitter = ThinkTagSplitter()
        val events = ArrayList<StreamChunk>()
        events += splitter.feed("<think>reason")
        events += splitter.flush()
        assertEquals("reason", reasoning(events))
        assertEquals("", text(events))
    }

    @Test
    fun `plain text is unchanged`() {
        val (events, _) = run(listOf("你", "好"))
        assertEquals(listOf("你", "好"), events.filterIsInstance<StreamChunk.TextDelta>().map { it.text })
    }

    @Test
    fun `chunk assembler emits reasoning and visible text`() {
        val assembler = ChunkAssembler()
        val events = ArrayList<StreamChunk>()
        events += assembler.start()
        events += assembler.onToken("<think>思考")
        events += assembler.onToken("中")
        events += assembler.onToken("</think>")
        events += assembler.onToken("答案")
        events += assembler.finish(FinishReason.STOP, 7, 5)
        assertEquals("思考中", reasoning(events))
        assertEquals("答案", text(events))
        val end = events.filterIsInstance<StreamChunk.BlockEnd>().single().block as ContentBlock.Text
        assertEquals("答案", end.text)
    }

    @Test
    fun `tool assembler keeps think out of tool scanner`() {
        val assembler = LocalToolCallAssembler("call")
        val events = ArrayList<StreamChunk>()
        events += assembler.start()
        events += assembler.onToken("<think>思考 <tool_call>{\"name\":\"calculate\",\"arguments\":{}}</tool_call></think>")
        events += assembler.onToken("- 正文")
        events += assembler.finish(FinishReason.STOP, 1, 1)
        assertEquals("思考 <tool_call>{\"name\":\"calculate\",\"arguments\":{}}</tool_call>", reasoning(events))
        assertTrue(events.none { it is StreamChunk.BlockStart && it.type == BlockType.TOOL_CALL })
        assertEquals("- 正文", text(events))
    }
}