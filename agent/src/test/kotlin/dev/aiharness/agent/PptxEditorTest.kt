package dev.aiharness.agent

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PptxEditorTest {
    @get:Rule val temp = TemporaryFolder()

    private fun slide(vararg paragraphs: String): String =
        "<p:sld xmlns:p='urn:p' xmlns:a='urn:a'><p:cSld><p:spTree><p:sp><p:txBody><a:bodyPr/>${paragraphs.joinToString("")}</p:txBody></p:sp></p:spTree></p:cSld></p:sld>"

    private fun para(vararg runs: String) = "<a:p><a:pPr algn=\"l\"/>${runs.joinToString("") { "<a:r><a:rPr b=\"1\"/><a:t>$it</a:t></a:r>" }}</a:p>"

    private fun pptx(slides: Map<Int, String>): ByteArray {
        val parts = linkedMapOf("[Content_Types].xml" to "<Types/>")
        slides.forEach { (n, xml) -> parts["ppt/slides/slide$n.xml"] = xml }
        parts["ppt/slideLayouts/slideLayout1.xml"] = slide(para("{{name}}"))
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> parts.forEach { (n, c) -> z.putNextEntry(ZipEntry(n)); z.write(c.toByteArray()); z.closeEntry() } }
        return out.toByteArray()
    }

    private fun standard() = pptx(linkedMapOf(2 to slide(para("第二页")), 10 to slide(para("第十页")), 1 to slide(para("Hello {{na", "me}}"), para("尾 & 注"))))

    @Test fun textFollowsSlideNumberOrder() {
        assertEquals(
            "--- 第 1 页 ---\nHello {{name}}\n尾 & 注\n--- 第 2 页 ---\n第二页\n--- 第 3 页 ---\n第十页",
            PptxEditor.text(standard()),
        )
    }

    @Test fun replacesAcrossRunsKeepsFormattingAndSkipsLayouts() {
        val file = standard()
        val result = PptxEditor.replace(file, "{{name}}", "世界")
        assertEquals(1, result.count)
        val before = OoxmlPackage.read(file)
        val after = OoxmlPackage.read(result.bytes)
        assertEquals(before.names(), after.names())
        assertTrue(PptxEditor.text(result.bytes).contains("Hello 世界"))
        assertTrue(after.text("ppt/slides/slide1.xml")!!.contains("<a:rPr b=\"1\"/>"))
        assertFalse(after.text("ppt/slides/slide1.xml")!!.contains("xml:space"))
        assertEquals(before.text("ppt/slideLayouts/slideLayout1.xml"), after.text("ppt/slideLayouts/slideLayout1.xml"))
        assertEquals(before.text("ppt/slides/slide2.xml"), after.text("ppt/slides/slide2.xml"))
    }

    @Test fun replacesEverywhereAndEscapesEntities() {
        val file = pptx(linkedMapOf(1 to slide(para("x"), para("x")), 2 to slide(para("x"))))
        val result = PptxEditor.replace(file, "x", "a<b & c")
        assertEquals(3, result.count)
        assertTrue(OoxmlPackage.read(result.bytes).text("ppt/slides/slide1.xml")!!.contains("a&lt;b &amp; c"))
        assertEquals("a<b & c", PptxEditor.text(result.bytes).lines()[1])
    }

    @Test fun matchesEscapedSourceText() {
        val result = PptxEditor.replace(standard(), "尾 & 注", "完")
        assertEquals(1, result.count)
        assertTrue(PptxEditor.text(result.bytes).contains("完"))
    }

    @Test fun noMatchReturnsOriginalBytesAndRejectsBadInput() {
        val file = standard()
        val miss = PptxEditor.replace(file, "不存在", "x")
        assertEquals(0, miss.count)
        assertContentEquals(file, miss.bytes)
        assertFailsWith<IllegalArgumentException> { PptxEditor.replace(file, "", "x") }
        val noSlides = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z -> z.putNextEntry(ZipEntry("[Content_Types].xml")); z.write("<Types/>".toByteArray()); z.closeEntry() } }.toByteArray()
        assertFailsWith<IllegalArgumentException> { PptxEditor.text(noSlides) }
    }

    @Test fun toolsReadReplaceAndUndo() = runTest {
        val root = temp.newFolder()
        val fs = SafeFileSystem(root)
        val ops = FileOperations(fs)
        val tools = OfficeEditTools(fs, ops)
        suspend fun call(name: String, args: String) = tools.definitions.first { it.name == name }.executor.execute(args)
        val original = standard()
        File(root, "s.pptx").writeBytes(original)
        val read = call("pptx_read", """{"path":"s.pptx"}""")
        assertFalse(read.isError, read.content)
        assertTrue(read.content.contains("--- 第 2 页 ---\n第二页"))
        val edited = call("pptx_replace", """{"path":"s.pptx","find":"第二页","replace":"次页"}""")
        assertFalse(edited.isError, edited.content)
        assertTrue(call("pptx_read", """{"path":"s.pptx"}""").content.contains("次页"))
        assertFalse(ops.restoreToken(edited.content.substringAfter("undo_token=")).isError)
        assertContentEquals(original, File(root, "s.pptx").readBytes())
        assertTrue(call("pptx_replace", """{"path":"s.pptx","find":"第二页"}""").isError)
        File(root, "a.docx").writeBytes(original)
        assertTrue(call("pptx_read", """{"path":"a.docx"}""").isError)
    }
}
