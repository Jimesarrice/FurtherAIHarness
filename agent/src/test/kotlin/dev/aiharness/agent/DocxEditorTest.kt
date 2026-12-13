package dev.aiharness.agent

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class DocxEditorTest {
    private val ns = "xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'"

    private fun docx(body: String, styles: String = "<w:styles/>"): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            mapOf(
                "[Content_Types].xml" to "<Types/>",
                "word/document.xml" to "<w:document $ns><w:body>$body</w:body></w:document>",
                "word/styles.xml" to styles,
            ).forEach { (name, content) ->
                z.putNextEntry(ZipEntry(name))
                z.write(content.toByteArray())
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun document(bytes: ByteArray) = OoxmlPackage.read(bytes).text("word/document.xml")!!

    private fun visible(bytes: ByteArray) = document(bytes).replace("</w:p>", "¶").replace(Regex("<[^>]+>"), "")

    @Test fun replacesPlaceholderSplitAcrossRuns() {
        val source = docx("<w:p><w:r><w:t>Hello {{na</w:t></w:r><w:r><w:rPr><w:b/></w:rPr><w:t>me}}</w:t></w:r><w:r><w:t>!</w:t></w:r></w:p>")
        val result = DocxEditor.fillTemplate(source, mapOf("name" to "王小明"))
        assertEquals(1, result.count)
        assertEquals("Hello 王小明!¶", visible(result.bytes))
        assertTrue(document(result.bytes).contains("<w:rPr><w:b/></w:rPr>"))
    }

    @Test fun keepsOtherPartsByteIdenticalAndInOrder() {
        val source = docx("<w:p><w:r><w:t>a</w:t></w:r></w:p>", styles = "<w:styles><x/></w:styles>")
        val result = DocxEditor.replace(source, "a", "b")
        val before = OoxmlPackage.read(source)
        val after = OoxmlPackage.read(result.bytes)
        assertEquals(before.names(), after.names())
        assertEquals(before.text("word/styles.xml"), after.text("word/styles.xml"))
        assertEquals("b¶", visible(result.bytes))
    }

    @Test fun matchesAndEscapesXmlEntities() {
        val source = docx("<w:p><w:r><w:t>A&amp;B</w:t></w:r></w:p>")
        val result = DocxEditor.replace(source, "A&B", "<x> & y")
        assertEquals(1, result.count)
        assertTrue(document(result.bytes).contains("&lt;x&gt; &amp; y"))
    }

    @Test fun noMatchReturnsOriginalBytes() {
        val source = docx("<w:p><w:r><w:t>abc</w:t></w:r></w:p>")
        val result = DocxEditor.replace(source, "zzz", "q")
        assertEquals(0, result.count)
        assertContentEquals(source, result.bytes)
    }

    @Test fun selfClosingParagraphDoesNotSwallowNextParagraph() {
        val source = docx("<w:p/><w:p><w:r><w:t>x</w:t></w:r></w:p><w:p><w:r><w:t>x</w:t></w:r></w:p>")
        val result = DocxEditor.replace(source, "x", "y")
        assertEquals(2, result.count)
    }

    @Test fun addsXmlSpacePreserveWhenTextGainsEdgeSpaces() {
        val source = docx("<w:p><w:r><w:t>a{{k}}</w:t></w:r></w:p>")
        val result = DocxEditor.fillTemplate(source, mapOf("k" to " b "))
        assertTrue(document(result.bytes).contains("xml:space='preserve'"))
        assertEquals("a b ¶", visible(result.bytes))
    }
}
