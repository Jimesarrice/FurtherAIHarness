package dev.aiharness.device

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDAcroForm
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDTextField
import com.tom_roush.pdfbox.text.PDFTextStripper
import dev.aiharness.agent.*
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PdfEditToolsTest {
    @get:Rule val temp = TemporaryFolder()

    private class Env(val root: File, val files: FileOperations, val tools: List<ToolDefinition>)

    private fun env(): Env {
        val root = temp.newFolder()
        val fs = SafeFileSystem(root)
        val files = FileOperations(fs)
        return Env(root, files, PdfEditTools(ApplicationProvider.getApplicationContext<Context>(), fs, files).definitions)
    }

    private suspend fun Env.call(name: String, build: JsonObjectBuilder.() -> Unit): ToolResult =
        tools.first { it.name == name }.executor.execute(buildJsonObject(build).toString())

    private fun textPdf(file: File) = PDDocument().use { doc ->
        val page = PDPage().also { doc.addPage(it) }
        PDPageContentStream(doc, page).use { s ->
            s.beginText(); s.setFont(PDType1Font.HELVETICA, 12f); s.newLineAtOffset(72f, 700f); s.showText("Hello World Hello"); s.endText()
        }
        doc.save(file)
    }

    private fun formPdf(file: File) = PDDocument().use { doc ->
        val page = PDPage().also { doc.addPage(it) }
        val form = PDAcroForm(doc).also { doc.documentCatalog.acroForm = it }
        form.defaultResources = PDResources().apply { put(COSName.getPDFName("Helv"), PDType1Font.HELVETICA) }
        form.defaultAppearance = "/Helv 0 Tf 0 g"
        val field = PDTextField(form).apply { partialName = "name"; defaultAppearance = "/Helv 12 Tf 0 g" }
        form.fields.add(field)
        field.widgets[0].apply { rectangle = PDRectangle(50f, 700f, 200f, 20f); this.page = page }
        page.annotations = listOf(field.widgets[0])
        doc.save(file)
    }

    @Test fun highlightCoversTheMatchedWordAndUndoRestoresTheFile() = runTest {
        val e = env(); val pdf = File(e.root, "a.pdf").also(::textPdf); val before = FileOperations.hash(pdf)
        val r = e.call("pdf_annotate") { put("path", pdf.path); put("action", "highlight"); put("page", 1); put("text", "World"); put("occurrence", 1) }
        assertFalse(r.isError, r.content)
        assertEquals(listOf("application/pdf"), r.media.map { it.mimeType }, "批注结果须带 PDF 入口")
        assertEquals(pdf.canonicalFile, File(r.media.single().path).canonicalFile)
        PDDocument.load(pdf).use { doc ->
            val annotations = doc.getPage(0).annotations
            assertEquals(1, annotations.size)
            assertEquals("Highlight", annotations[0].subtype)
            val box = annotations[0].rectangle
            val q = (annotations[0] as com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationTextMarkup).quadPoints
            assertEquals(8, q.size)
            assertTrue(q[0] in 102f..104f, "quad left=${q[0]}")
            assertTrue(q[2] - q[0] in 29f..34f, "quad width=${q[2] - q[0]}")
            assertTrue(q[5] in 696.5f..698.5f && q[1] in 708.5f..710.5f, "quad y=${q[5]}..${q[1]}")
            assertTrue(box.lowerLeftX <= q[0] && box.upperRightX >= q[2] && box.lowerLeftY <= q[5] && box.upperRightY >= q[1], "rect must contain quads")
        }
        assertFalse(e.files.restoreToken(r.content.substringAfter("undo_token=").trim()).isError)
        assertEquals(before, FileOperations.hash(pdf))
    }

    @Test fun highlightHonoursOccurrenceAndReportsMissingText() = runTest {
        val e = env(); val pdf = File(e.root, "a.pdf").also(::textPdf)
        assertFalse(e.call("pdf_annotate") { put("path", pdf.path); put("action", "highlight"); put("page", 1); put("text", "hello"); put("occurrence", 2) }.isError)
        PDDocument.load(pdf).use { assertEquals(1, it.getPage(0).annotations.size) }
        val before = FileOperations.hash(pdf)
        val miss = e.call("pdf_annotate") { put("path", pdf.path); put("action", "highlight"); put("page", 1); put("text", "absent") }
        assertTrue(miss.isError); assertTrue(miss.content.contains("没有找到"))
        assertEquals(before, FileOperations.hash(pdf))
    }

    @Test fun noteIsAddedInsidePageAndRejectedOutside() = runTest {
        val e = env(); val pdf = File(e.root, "a.pdf").also(::textPdf)
        val ok = e.call("pdf_annotate") { put("path", pdf.path); put("action", "note"); put("page", 1); put("x", 100); put("y", 100); put("contents", "请核对") }
        assertFalse(ok.isError, ok.content)
        PDDocument.load(pdf).use { doc -> doc.getPage(0).annotations.single().also { assertEquals("Text", it.subtype); assertEquals("请核对", it.contents) } }
        val before = FileOperations.hash(pdf)
        assertTrue(e.call("pdf_annotate") { put("path", pdf.path); put("action", "note"); put("page", 1); put("x", 9999); put("y", 100); put("contents", "x") }.isError)
        assertTrue(e.call("pdf_annotate") { put("path", pdf.path); put("action", "note"); put("page", 2); put("x", 10); put("y", 10); put("contents", "x") }.isError)
        assertEquals(before, FileOperations.hash(pdf))
    }

    @Test fun formListFillAndFlatten() = runTest {
        val e = env(); val pdf = File(e.root, "form.pdf").also(::formPdf)
        val list = e.call("pdf_form_fill") { put("path", pdf.path); put("action", "list") }
        assertFalse(list.isError, list.content); assertTrue(list.content.contains("name | text"), list.content)
        val fill = e.call("pdf_form_fill") { put("path", pdf.path); put("action", "fill"); put("values", buildJsonObject { put("name", "Alice") }) }
        assertFalse(fill.isError, fill.content)
        PDDocument.load(pdf).use { assertEquals("Alice", it.documentCatalog.acroForm.getField("name").valueAsString) }
        val flat = e.call("pdf_form_fill") { put("path", pdf.path); put("action", "fill"); put("flatten", true); put("values", buildJsonObject { put("name", "Bob") }) }
        assertFalse(flat.isError, flat.content)
        PDDocument.load(pdf).use { doc ->
            assertTrue(doc.documentCatalog.acroForm?.fields.isNullOrEmpty())
            assertTrue(PDFTextStripper().getText(doc).contains("Bob"))
        }
    }

    @Test fun invalidFieldLeavesTheFileUntouched() = runTest {
        val e = env(); val pdf = File(e.root, "form.pdf").also(::formPdf); val before = FileOperations.hash(pdf)
        val r = e.call("pdf_form_fill") { put("path", pdf.path); put("action", "fill"); put("values", buildJsonObject { put("name", "Alice"); put("missing", "x") }) }
        assertTrue(r.isError); assertTrue(r.content.contains("missing"))
        assertEquals(before, FileOperations.hash(pdf))
        val plain = File(e.root, "plain.pdf").also(::textPdf)
        assertTrue(e.call("pdf_form_fill") { put("path", plain.path); put("action", "list") }.content.contains("没有表单字段"))
    }
}
