package dev.aiharness.feature.chat

import dev.aiharness.core.markdown.MarkdownNode as MarkdownBlock

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MarkdownTest {

    @Test
    fun `headings lists quotes and rules are parsed`() {
        val blocks = parseMarkdown(
            """
            # 标题
            - 一
            - 二
            > 引用
            ---
            """.trimIndent()
        )
        assertTrue(blocks.any { it is MarkdownBlock.Heading && it.level == 1 && it.text == "标题" })
        val list = blocks.filterIsInstance<MarkdownBlock.Bullets>().single()
        assertEquals(listOf("一", "二"), list.items.map { it.text })
        assertTrue(blocks.any { it is MarkdownBlock.Quote && it.text == "引用" })
        assertTrue(blocks.any { it is MarkdownBlock.Rule })
    }

    @Test
    fun `fenced code keeps language and body`() {
        val blocks = parseMarkdown(
            """
            ```kotlin
            val x = 1
            println(x)
            ```
            """.trimIndent()
        )
        val code = blocks.filterIsInstance<MarkdownBlock.Code>().single()
        assertEquals("kotlin", code.language)
        assertEquals("val x = 1\nprintln(x)", code.code)
    }

    @Test
    fun `tables and task lists are parsed`() {
        val blocks = parseMarkdown(
            """
            | 名称 | 值 |
            | --- | --- |
            | a | 1 |

            - [x] 完成
            - [ ] 待办
            """.trimIndent()
        )
        val table = blocks.filterIsInstance<MarkdownBlock.Table>().single()
        assertEquals(listOf("名称", "值"), table.headers)
        assertEquals(listOf(listOf("a", "1")), table.rows)
        val list = blocks.filterIsInstance<MarkdownBlock.Bullets>().single()
        assertEquals(listOf(true, false), list.items.map { it.checked })
    }

    @Test
    fun `images are split out of paragraphs`() {
        val blocks = parseMarkdown("看图 ![示例](https://example.com/a.png) 再说")
        val image = blocks.filterIsInstance<MarkdownBlock.Image>().single()
        assertEquals("示例", image.alt)
        assertEquals("https://example.com/a.png", image.source)
        val paragraph = blocks.filterIsInstance<MarkdownBlock.Paragraph>().single()
        assertEquals("看图  再说", paragraph.text)
    }

    @Test
    fun `inline styles cover bold italic strike code and links`() {
        val text = buildInlineMarkdown(
            "**粗** *斜* ~~删~~ `码` [链接](https://example.com)",
            Color.Transparent,
            Color.Blue,
        )
        assertEquals("粗 斜 删 码 链接", text.text)
        assertTrue(text.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })
        assertTrue(text.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
        assertTrue(text.spanStyles.any { it.item.textDecoration == TextDecoration.LineThrough })
        assertTrue(text.spanStyles.any { it.item.fontFamily == FontFamily.Monospace })
        val links = text.getLinkAnnotations(0, text.length)
        assertTrue(links.isNotEmpty())
        assertTrue(links.any { it.item is LinkAnnotation.Url })
    }

    @Test
    fun `identifier underscores stay literal while word emphasis works`() {
        val text = buildInlineMarkdown("AUDIT_PRIVATE_A a__b__c _italic_", Color.Transparent)
        assertEquals("AUDIT_PRIVATE_A a__b__c italic", text.text)
        assertTrue(text.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
    }

    @Test
    fun `unmatched inline markers stay literal`() {
        assertEquals("**未闭合", markdownLite("**未闭合", Color.Transparent).text)
        assertEquals("`代码", markdownLite("`代码", Color.Transparent).text)
    }
}