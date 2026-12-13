package dev.aiharness.feature.workspace

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DocxTextExtractorTest {

    @Test
    fun `docx text is extracted with paragraphs and entities decoded`() {
        val bytes = SimpleDocxWriter.write("标题\n\n正文 <tag> & \"quoted\"")
        val text = DocxTextExtractor.extract(bytes)
        assertTrue(text.contains("标题"))
        assertTrue(text.contains("正文 <tag> & \"quoted\""))
        assertTrue(text.contains("\n"), "段落应保留换行")
    }

    @Test
    fun `docx without document xml fails explicitly`() {
        val bytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("word/other.xml"))
                zip.write("<x/>".toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()

        assertFailsWith<IllegalStateException> {
            DocxTextExtractor.extract(bytes)
        }
    }

    @Test
    fun `extension detection is case insensitive`() {
        assertTrue(FileTextExtractor.extensionOf("Report.DOCX") == "docx")
        assertTrue(FileTextExtractor.extensionOf("notes.md") == "md")
        assertTrue(FileTextExtractor.extensionOf(null).isEmpty())
    }
}
