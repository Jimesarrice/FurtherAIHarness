package dev.aiharness.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 简化 HTML 正文抽取（08 分册 §3）：title 抽取 + 去脚本/样式/标签 + 实体解码。 */
class HtmlExtractorTest {

    @Test
    fun extractTitle() {
        val html = "<html><head><title>Example Domain</title></head><body><p>Hi</p></body></html>"
        assertEquals("Example Domain", HtmlExtractor.extractTitle(html))
    }

    @Test
    fun extractTitleNullWhenAbsent() {
        assertNull(HtmlExtractor.extractTitle("<html><body><p>Hi</p></body></html>"))
    }

    @Test
    fun stripsScriptAndStyle() {
        val html = "<script>var secret=1;</script><style>.x{color:red}</style><p>Visible text</p>"
        val text = HtmlExtractor.toText(html)
        assertTrue(text.contains("Visible text"))
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("color:red"))
    }

    @Test
    fun stripsTagsAndDecodesEntities() {
        val html = "<p>A &amp; B &lt;tag&gt; &quot;q&quot;</p>"
        val text = HtmlExtractor.toText(html)
        assertTrue(text.contains("A & B <tag> \"q\""))
        assertFalse(text.contains("<p>"))
    }

    @Test
    fun collapsesWhitespace() {
        val html = "<p>line   one</p>\n\n\n<p>line\ttwo</p>"
        val text = HtmlExtractor.toText(html)
        assertFalse(text.contains("   "))
        assertTrue(text.contains("line one"))
        assertTrue(text.contains("line two"))
    }

    @Test
    fun noscriptRemoved() {
        val html = "<noscript>enable js</noscript><p>content</p>"
        val text = HtmlExtractor.toText(html)
        assertFalse(text.contains("enable js"))
        assertTrue(text.contains("content"))
    }
}