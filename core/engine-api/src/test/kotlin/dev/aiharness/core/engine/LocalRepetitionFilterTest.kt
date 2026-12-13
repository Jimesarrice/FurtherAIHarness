package dev.aiharness.core.engine

import org.junit.Test
import kotlin.test.*

class LocalRepetitionFilterTest {
    @Test fun `large chunk truncates exactly at fifth sentence and block matches deltas`() {
        val filter=LocalRepetitionFilter();filter.accept(StreamChunk.BlockStart(0,BlockType.TEXT))
        val result=filter.accept(StreamChunk.TextDelta(0,"重复的句子。".repeat(8)+"不应出现"))
        val text=result.filterIsInstance<StreamChunk.TextDelta>().single().text
        assertEquals("重复的句子。".repeat(5),text)
        assertEquals(text,(result.filterIsInstance<StreamChunk.BlockEnd>().single().block as ContentBlock.Text).text)
        assertEquals(FinishReason.STOP,result.filterIsInstance<StreamChunk.Finish>().single().reason)
        assertTrue(filter.accept(StreamChunk.TextDelta(0,"after")).isEmpty())
    }
    @Test fun `tool arguments are not treated as repetitive prose`() {
        val filter=LocalRepetitionFilter()
        val call=StreamChunk.ToolCallDelta(0,"id","file_write","重复的句子。".repeat(8))
        assertEquals(listOf(call),filter.accept(call));assertFalse(filter.stopped)
    }
    @Test fun `reasoning and visible answers have independent repetition history`() {
        val filter=LocalRepetitionFilter()
        filter.accept(StreamChunk.ReasoningDelta(0,"这是相同句子。".repeat(4)))
        filter.accept(StreamChunk.TextDelta(1,"这是相同句子。"))
        assertFalse(filter.stopped)
    }
}
