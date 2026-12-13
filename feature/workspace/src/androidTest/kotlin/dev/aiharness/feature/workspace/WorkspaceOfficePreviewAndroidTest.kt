package dev.aiharness.feature.workspace

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the actual Android SAX provider, rather than the JVM JAXP implementation. */
@RunWith(AndroidJUnit4::class)
class WorkspaceOfficePreviewAndroidTest {
    @Test
    fun platformReaderPreviewsOrdinaryDocxAndRejectsDoctype() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val docx = File.createTempFile("office-test-", ".docx", cache)
        val document = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>Hello &amp; Android</w:t></w:r></w:p></w:body></w:document>"""
        try {
            writeDocx(docx, document)
            val preview = readWorkspaceOffice(WorkspacePreviewSource { docx }, WorkspaceDocumentFormat.DOCX) {}
            assertEquals(OfficeContent.Word(listOf(WordBlock.Paragraph("Hello & Android"))), preview.content)

            writeDocx(docx, "<!DOCTYPE w:document>$document")
            assertEquals(
                WorkspacePreviewResult.Failed(PreviewFailure.INVALID),
                previewResult { readWorkspaceOffice(WorkspacePreviewSource { docx }, WorkspaceDocumentFormat.DOCX) {} },
            )
        } finally {
            docx.delete()
        }
    }

    private fun writeDocx(file: File, document: String) {
        ZipOutputStream(file.outputStream()).use { zip ->
            val entries = mapOf(
                "[Content_Types].xml" to """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
                "_rels/.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="main" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
                "word/document.xml" to document,
            )
            for ((part, xml) in entries) {
                zip.putNextEntry(ZipEntry(part))
                zip.write(xml.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }
}
