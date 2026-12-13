package dev.aiharness.core.engine

import org.junit.Test
import kotlin.test.*

class SentenceRepetitionGuardTest {
    @Test fun `fifth repeated sentence stops across token boundaries`() {
        val g=SentenceRepetitionGuard()
        repeat(4){assertFalse(g.feed("这是一"));assertFalse(g.feed("句重复。"))}
        assertTrue(g.feed("这是一句重复。"))
    }
    @Test fun `ordinary repeated words and nonadjacent sentences remain valid`() {
        val g=SentenceRepetitionGuard()
        assertFalse(g.feed("你好世界。今天下雨。你好世界。明天晴天。你好世界。"))
        assertFalse(g.feed("变量变量变量变量变量"))
    }
    @Test fun `multi sentence loop is detected`() {
        val g=SentenceRepetitionGuard()
        repeat(4){assertFalse(g.feed("第一句话。第二句话。"))}
        assertTrue(g.feed("第一句话。第二句话。"))
    }
    @Test fun `English sentence split chunks`() {
        val g=SentenceRepetitionGuard()
        repeat(4){assertFalse(g.feed("This is the same sentence."))}
        assertTrue(g.feed("This is the same sentence."))
    }
}
