package dev.aiharness.feature.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MarkdownLiteTest {

    @Test
    fun `bold markers are stripped and styled`() {
        val out = markdownLite("这是**重点**内容", Color.Transparent)
        assertEquals("这是重点内容", out.text)
        assertTrue(out.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })
    }

    @Test
    fun `inline code is monospaced`() {
        val out = markdownLite("运行 `gradlew test` 即可", Color.Transparent)
        assertEquals("运行 gradlew test 即可", out.text)
        assertTrue(out.spanStyles.any { it.item.fontFamily == FontFamily.Monospace })
    }

    @Test
    fun `unmatched markers stay literal`() {
        assertEquals("**未闭合", markdownLite("**未闭合", Color.Transparent).text)
        assertEquals("`code", markdownLite("`code", Color.Transparent).text)
    }

    @Test
    fun `plain text is unchanged`() {
        val text = "普通文本，无标记。"
        val out = markdownLite(text, Color.Transparent)
        assertEquals(text, out.text)
        assertTrue(out.spanStyles.isEmpty())
    }

    @Test
    fun `bold does not span newlines`() {
        val out = markdownLite("**第一行\n第二行**", Color.Transparent)
        assertEquals("**第一行\n第二行**", out.text)
        assertTrue(out.spanStyles.none { it.item.fontStyle == FontStyle.Italic })
    }
}
