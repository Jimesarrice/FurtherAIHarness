package dev.aiharness.feature.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** web_search 结果 → 可点击引用卡片（标题 + URL）。 */
class CitationParsingTest {

    @Test
    fun `parses numbered results with urls`() {
        val text = """
            搜索来源：DeepSeek 搜索 API

            [1] 第一条标题
            https://example.com/a
            摘要 A
            [2] 第二条
            https://example.com/b
        """.trimIndent()
        val citations = parseCitations(text)
        assertEquals(2, citations.size)
        assertEquals(CitationUi("第一条标题", "https://example.com/a"), citations[0])
        assertEquals("第二条", citations[1].title)
    }

    @Test
    fun `ignores entries without http url`() {
        val text = "[1] 无链接\n不是网址\n[2] 有链接\nhttps://example.com/c"
        assertEquals(listOf("https://example.com/c"), parseCitations(text).map { it.url })
    }

    @Test
    fun `deduplicates and caps at eight`() {
        val body = (1..12).joinToString("\n") { i ->
            "[$i] 标题$i\nhttps://example.com/${i % 10}"
        }
        val citations = parseCitations(body)
        assertEquals(8, citations.size)
        assertEquals(citations.size, citations.map { it.url }.toSet().size)
    }

    @Test
    fun `plain text yields no citations`() {
        assertTrue(parseCitations("普通回答，没有来源。").isEmpty())
        assertTrue(parseCitations("").isEmpty())
    }
}
