package dev.aiharness.device

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationTextMarkup
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.device.video.VideoStudioEntryPoint
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.AssumptionViolatedException
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.w3c.dom.Element
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class S6OfficeDeviceTest {
    @Test fun wordReplaceAndUndo() = s6Case("wordReplaceAndUndo", "template.docx") {
        val file = file("template.docx")
        val originalHash = file.sha256()
        val find = "合同编号：ABC-2026-001"
        val replacement = "合同编号：XYZ-2026-009"
        val before = body("office_read", file)
        val tableBefore = wordTables(file)
        assertTrue("Missing split-run sentence", before.contains(find))
        assertTrue("Missing Chinese paragraph outside contract identifier", HAN.containsMatchIn(before.replace(find, "")))
        assertTrue("Fixture must have a table", tableBefore.isNotEmpty())
        val edit = call("office_replace", file, "find" to find, "replace" to replacement)
        verifyingUndo(file, originalHash, edit, "replace_undo") {
            assertEquals("已替换 1 处", edit.lineSequence().first())
            assertEquals(before.replace(find, replacement), body("office_read", file))
            val tableAfter = wordTables(file)
            val unchanged = tableBefore == tableAfter
            details.put("table_xml_unchanged", unchanged)
            assertTrue("Table markup (including merged cells) changed", unchanged)
        }
    }

    @Test fun wordFillTemplate() = s6Case("wordFillTemplate", "template.docx") {
        val file = file("template.docx")
        val out = file("filled.docx")
        val originalHash = file.sha256()
        val before = body("office_read", file)
        for (key in listOf("name", "date", "amount")) assertTrue("Missing $key", "{{$key}}" in before)
        val edit = call("office_fill_template", file,
            "destination" to out.workspacePath(), "values" to json("name" to "Alice S6"))
        val missing = edit.lineSequence().single { it.startsWith("未填充占位符：") }
            .substringAfter('：').split(", ").toSet()
        details.put("unfilled_placeholders", JSONArray(missing.toList()))
        assertEquals(setOf("{{date}}", "{{amount}}"), missing)
        assertTrue(edit.lineSequence().any { it == "填充 1 处" })
        assertEquals(before.replace("{{name}}", "Alice S6"), body("office_read", out))
        assertEquals("Template was modified", originalHash, file.sha256())
    }

    @Test fun wordTableEdit() = s6Case("wordTableEdit", "template.docx") {
        val file = file("template.docx")
        suspend fun table(action: String, vararg args: Pair<String, Any>) =
            call("office_table_edit", file, "table" to 1, "action" to action, *args)
        suspend fun readRows(): List<List<String>> = table("read").let { response ->
            tsv(response).also { assertEquals("rows=${it.size} table=1", response.lineSequence().first()) }
        }
        val before = readRows()
        val tableXml = wordTables(file).single()
        assertEquals(3, before.size)
        assertTrue("Missing merged cell in fixture", listOf("<w:gridSpan", "<w:vMerge", "<w:hMerge").any { it in tableXml })
        val newText = "更新后的单元格"
        assertTrue("set_cells must change the cell", before.first().first() != newText)
        assertTrue(table("set_cells", "row" to 1, "col" to 1,
            "values" to listOf(listOf(newText))).startsWith("已执行 set_cells（影响 1 个单元格）"))
        val updated = listOf(listOf(newText) + before.first().drop(1)) + before.drop(1)
        assertEquals(updated, readRows())
        val appended = List(before.last().size) { "新增${it + 1}" }
        assertTrue(table("append_row", "values" to appended).startsWith("已执行 append_row（影响 ${appended.size} 个单元格）"))
        assertEquals(updated + listOf(appended), readRows())
        assertTrue(table("delete_row", "row" to 2).startsWith("已执行 delete_row"))
        assertEquals(listOf(updated[0], updated[2], appended), readRows())
    }

    @Test fun excelReadRange() = s6Case("excelReadRange", "sheet.xlsx") {
        val result = call("xlsx_read_range", file("sheet.xlsx"), "sheet" to "Sheet1", "range" to "A1:D4")
        val rows = tsv(result)
        assertEquals("sheets=Sheet1|Sheet2 rows=4", result.lineSequence().first())
        assertEquals(List(4) { 4 }, rows.map { it.size })
        assertTrue("Expected populated headers", rows.first().all { it.isNotBlank() })
        assertEquals("Long fixture order ID lost", ORIGINAL_ORDER_ID, rows[1][3])
        assertEquals("=SUM(B2:B3)", rows[3][1])
        assertEquals("5", rows[3][2])
    }

    @Test fun excelWriteRange() = s6Case("excelWriteRange", "sheet.xlsx") {
        val file = file("sheet.xlsx")
        val sheet1 = worksheetPart(file, "Sheet1")
        val sheet2 = worksheetPart(file, "Sheet2")
        val sheet2Hash = requireNotNull(zipHashes(file) { it == sheet2 }[sheet2])
        val chain = "xl/calcChain.xml"
        val chainBefore = zipPart(file, chain) != null
        details.put("calc_chain_before", chainBefore)
        assertTrue("Fixture must exercise removal of calcChain.xml", chainBefore)
        val number = "345.67"
        val formula = "=SUM(B2:B3)"
        val orderId = "9876543210123456"
        val edit = call("xlsx_write_range", file, "sheet" to "Sheet1", "start" to "A6",
            "values" to listOf(listOf(number, formula, orderId)))
        assertEquals("已写入 3 个单元格", edit.lineSequence().first())
        val rows = tsv(call("xlsx_read_range", file, "sheet" to "Sheet1", "range" to "A6:C6"))
        assertEquals(listOf(listOf(number, formula, orderId)), rows)

        val sheet = xmlPart(file, sheet1)
        val cells = sheet.elements("c").associateBy { it.getAttribute("r") }
        val numeric = cells.getValue("A6")
        val formulaCell = cells.getValue("B6")
        val idCell = cells.getValue("C6")
        val after = zipHashes(file) { it == sheet2 || it == chain }
        val dangling = listOf("[Content_Types].xml", "xl/_rels/workbook.xml.rels").filter {
            requireNotNull(zipPart(file, it)).toString(Charsets.UTF_8).contains("calcChain")
        }
        details.put("worksheet_checks", json(
            "sheet2_part" to sheet2, "sheet2_before_sha256" to sheet2Hash,
            "sheet2_after_sha256" to after[sheet2], "order_id_cell_type" to idCell.getAttribute("t"),
            "calc_chain_after" to (chain in after), "dangling_calc_chain_refs" to dangling,
        ))
        assertTrue(numeric.getAttribute("t") in setOf("", "n"))
        assertEquals(number, numeric.elements("v").single().textContent)
        assertEquals(formula.drop(1), formulaCell.elements("f").single().textContent)
        assertEquals("inlineStr", idCell.getAttribute("t"))
        assertEquals(orderId, idCell.elements("t").single().textContent)
        assertFalse("Writer did not remove calcChain.xml", chain in after)
        assertTrue("Dangling calcChain references: $dangling", dangling.isEmpty())
        assertEquals("Sheet2 bytes changed", sheet2Hash, after[sheet2])
    }

    @Test fun pptReadAndReplace() = s6Case("pptReadAndReplace", "deck.pptx") {
        val file = file("deck.pptx")
        val title = "季度汇报 Q4"
        val owner = "{{owner}}"
        val before = body("pptx_read", file)
        val slides = before.split(Regex("--- 第 [12] 页 ---"))
        assertEquals(3, slides.size)
        assertTrue(title in slides[1])
        assertTrue(owner in slides[2])
        val layoutPrefix = "ppt/slideLayouts/"
        val masterPrefix = "ppt/slideMasters/"
        fun protectedParts() = zipHashes(file) { it.startsWith(layoutPrefix) || it.startsWith(masterPrefix) }
        val original = protectedParts()
        assertTrue(original.keys.any { it.startsWith(layoutPrefix) && it.endsWith(".xml") })
        assertTrue(original.keys.any { it.startsWith(masterPrefix) && it.endsWith(".xml") })
        details.put("protected_parts_before_sha256", JSONObject(original))
        for ((find, replacement) in listOf(title to "年度汇报 2026", owner to "Alice S6")) {
            val edit = call("pptx_replace", file, "find" to find, "replace" to replacement)
            val hashes = protectedParts()
            details.put("protected_parts_after_$find", JSONObject(hashes))
            assertEquals("已替换 1 处", edit.lineSequence().first())
            assertEquals("Layouts or masters changed", original, hashes)
        }
        assertEquals(before.replace(title, "年度汇报 2026").replace(owner, "Alice S6"), body("pptx_read", file))
    }
}

@RunWith(AndroidJUnit4::class)
class S6PdfDeviceTest {
    @Test fun pdfHighlightAndNoteUndo() = s6Case("pdfHighlightAndNoteUndo", "text.pdf") {
        val file = file("text.pdf")
        val originalHash = file.sha256()
        val highlight = call("pdf_annotate", file, "action" to "highlight", "page" to 1,
            "text" to "World", "occurrence" to 1)
        verifyingUndo(file, originalHash, highlight, "highlight_undo") {
            PDDocument.load(file).use { pdf ->
                val annotations = pdf.getPage(0).annotations
                val highlights = annotations.filter { it.subtype == "Highlight" }
                details.put("after_highlight", JSONArray(annotations.map { it.subtype }))
                assertEquals(1, pdf.numberOfPages)
                assertEquals(1, highlights.size)
                val markup = highlights.single() as PDAnnotationTextMarkup
                assertEquals(8, markup.quadPoints.size)
                assertTrue(highlight.startsWith("已在第 1 页添加 1 处高亮「World」"))
            }
        }
        val noteText = "S6 note on page 1"
        val note = call("pdf_annotate", file, "action" to "note", "page" to 1,
            "contents" to noteText, "x" to 72, "y" to 120)
        verifyingUndo(file, originalHash, note, "note_undo") {
            PDDocument.load(file).use { pdf ->
                val annotations = pdf.getPage(0).annotations
                val notes = annotations.filter { it.subtype == "Text" }
                details.put("after_note", JSONArray(notes.map { it.contents }))
                assertEquals(1, notes.size)
                assertEquals(noteText, notes.single().contents)
            }
        }
    }

    @Test fun pdfFormFillFlattenUndo() = s6Case("pdfFormFillFlattenUndo", "form.pdf") {
        val file = file("form.pdf")
        val originalHash = file.sha256()
        val listing = call("pdf_form_fill", file, "action" to "list")
        val fields = listing.lineSequence().drop(1).filter { it.isNotBlank() }.associate {
            val columns = it.split(" | ")
            columns[0] to columns[1]
        }
        assertEquals(mapOf("name" to "text", "city" to "text", "agree" to "checkbox"), fields)
        assertEquals(originalHash, file.sha256())
        val values = json("name" to "Alice", "city" to "Paris")
        val fill = call("pdf_form_fill", file, "action" to "fill", "values" to values)
        verifyingUndo(file, originalHash, fill, "fill_undo") {
            PDDocument.load(file).use { pdf ->
                val form = requireNotNull(pdf.documentCatalog.acroForm)
                val current = fields.keys.associateWith { form.getField(it)?.valueAsString }
                details.put("field_values", JSONObject(current))
                assertEquals("Alice", current["name"])
                assertEquals("Paris", current["city"])
                assertNotNull(current["agree"])
            }
        }
        val flatten = call("pdf_form_fill", file, "action" to "fill", "values" to values, "flatten" to true)
        verifyingUndo(file, originalHash, flatten, "flatten_undo") {
            PDDocument.load(file).use { pdf ->
                val remaining = pdf.documentCatalog.acroForm?.fieldTree?.map { it.fullyQualifiedName }.orEmpty()
                val text = PDFTextStripper().getText(pdf)
                details.put("flattened_fields", JSONArray(remaining))
                details.put("flattened_text", text)
                assertTrue("Interactive fields remain", remaining.isEmpty())
                assertTrue("Flattened values not extractable", "Alice" in text && "Paris" in text)
            }
        }
    }
}

@RunWith(AndroidJUnit4::class)
class S6ScanDeviceTest {
    @Test fun scanSkewOpenCv() = s6Case("scanSkewOpenCv", "scan_skew.png") {
        val processor = openCv()
        decode(file("scan_skew.png")).useBitmap { input ->
            val detection = processor.detect(input)
            val quad = detection ?: ScanQuad.inset(input.width, input.height)
            details.put("fallback", detection == null)
            details.put("corners", JSONArray(quad.points.map { json("x" to it.x, "y" to it.y) }))
            details.put("detected_area_ratio", detection?.areaRatio(input) ?: JSONObject.NULL)
            val overlay = requireNotNull(input.copy(Bitmap.Config.ARGB_8888, true))
            overlay.useBitmap {
                val path = Path().apply {
                    val first = quad.points.first()
                    moveTo(first.x, first.y)
                    quad.points.drop(1).forEach { lineTo(it.x, it.y) }
                    close()
                }
                Canvas(it).drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.RED; strokeWidth = 6f; style = Paint.Style.STROKE
                })
                details.put("corner_overlay", savePng("skew-corners", it))
            }
            val modes = JSONObject().also { details.put("processed_images", it) }
            for (mode in ScanEnhance.entries) {
                processor.process(input, quad, mode).useBitmap { output ->
                    val ratio = maxOf(output.width, output.height).toDouble() / minOf(output.width, output.height)
                    val label = mode.name.lowercase()
                    modes.put(label, json("width" to output.width, "height" to output.height,
                        "long_to_short_ratio" to ratio, "a4_absolute_deviation" to abs(ratio - 1.414),
                        "png" to savePng("skew-$label", output)))
                    assertTrue("$mode produced empty dimensions", output.width > 1 && output.height > 1)
                }
            }
            assertNotNull("OpenCV fell back on the skew fixture; inspect the saved overlay", detection)
            assertTrue("Detector corners must be valid and cover at least 20% of the image",
                quad.valid(input.width, input.height, .20))
        }
    }

    @Test fun scanFlatBlackAndWhite() = s6Case("scanFlatBlackAndWhite", "scan_flat.png") {
        val processor = openCv()
        decode(file("scan_flat.png")).useBitmap { input ->
            val right = input.width - 1f
            val bottom = input.height - 1f
            val fullPage = ScanQuad(listOf(ScanPoint(0f, 0f), ScanPoint(right, 0f),
                ScanPoint(right, bottom), ScanPoint(0f, bottom)))
            processor.process(input, fullPage, ScanEnhance.BW).useBitmap { output ->
                var black = 0L
                var white = 0L
                val row = IntArray(output.width)
                for (y in 0 until output.height) {
                    output.getPixels(row, 0, row.size, 0, y, row.size, 1)
                    row.forEach { pixel ->
                        if (pixel == Color.BLACK) black++
                        if (pixel == Color.WHITE) white++
                    }
                }
                val ratio = (black + white).toDouble() / (output.width.toLong() * output.height)
                details.put("bw", json("width" to output.width, "height" to output.height,
                    "black_pixels" to black, "white_pixels" to white, "binary_pixel_ratio" to ratio,
                    "png" to savePng("flat-bw", output)))
                assertTrue("BW output must be nonempty and contain both black and white", black > 0 && white > 0)
                assertTrue("Expected at least 95% black or white pixels, got $ratio", ratio >= .95)
            }
        }
    }

    @Test fun scanFlatMlKitOcr() = s6Case("scanFlatMlKitOcr", "scan_flat.png") {
        decode(file("scan_flat.png")).useBitmap { input ->
            val recognizer: PageTextRecognizer = MlKitPageTextRecognizer()
            val lines = recognizer.recognize(input)
            val text = lines.joinToString("\n") { it.text }
            details.put("recognized_text", text)
            details.put("line_box_count", lines.size)
            details.put("lines", JSONArray(lines.map { line ->
                line.bounds.let { json("text" to line.text, "left" to it.left, "top" to it.top,
                    "right" to it.right, "bottom" to it.bottom) }
            }))
            assertTrue("No OCR line box", lines.isNotEmpty())
            assertTrue("Missing fixture text", "2026" in text || "HELLO" in text.uppercase())
        }
    }

    @Test fun pdfOcrLayerPreservesAppearance() = s6Case("pdfOcrLayerPreservesAppearance", "scan_flat.png") {
        val image = file("scan_flat.png")
        val source = file("image-only.pdf")
        val destination = file("searchable.pdf")
        PDFBoxResourceLoader.init(context)
        imagePdf(image, source)
        val originalHash = source.sha256()
        assertTrue("Source must be image-only", pdfText(source).isBlank())
        val result = call("pdf_ocr_layer", source, "destination" to destination.workspacePath(), "pages" to "1")
        val extracted = pdfText(destination)
        details.put("extracted_text", extracted)
        val changedRatio = renderPdf(source).useBitmap { plain ->
            renderPdf(destination).useBitmap { withLayer -> pixelDifference(plain, withLayer) }
        }
        details.put("changed_pixel_ratio", changedRatio)
        details.put("unsupported_characters", result.lineSequence().single { it.startsWith("unsupported_characters=") }
            .substringAfter('=').toInt())
        assertTrue("OCR did not add a text layer to page 1", result.lineSequence().any { it == "ocr_pages=1" })
        assertTrue("Missing 2026 from searchable text", "2026" in extracted)
        assertTrue("More than 0.5% of rendered pixels changed: $changedRatio", changedRatio <= .005)
        assertEquals("OCR changed the source PDF", originalHash, source.sha256())
    }

    @Test fun scanChineseFontEmbedding() = s6Case("scanChineseFontEmbedding", "scan_flat.png") {
        val sample = "合同编号测试扫描文档"
        val fontDir = File("/system/fonts")
        val candidates = requireNotNull(fontDir.listFiles()) { "Cannot list $fontDir" }.filter {
            it.isFile && it.extension.lowercase() in setOf("ttf", "otf", "ttc", "otc")
        }.map { it.absolutePath }.sorted()
        val coverage = JSONObject()
        details.put("candidate_font_files", JSONArray(candidates))
        details.put("sample", sample)
        details.put("requested_characters", sample.length)
        details.put("font_for_character", coverage)
        // Null means the measurement did not complete (e.g. a font fails during PDF save).
        details.put("unsupported_characters", JSONObject.NULL)
        details.put("embedded_character_count", JSONObject.NULL)
        details.put("can_embed_subset", JSONObject.NULL)
        val source = file("chinese-source.pdf")
        val out = file("chinese-searchable.pdf")
        PDFBoxResourceLoader.init(context)
        imagePdf(file("scan_flat.png"), source)
        // Deterministic OCR boxes: this measures the real *device fonts*, not Chinese OCR accuracy.
        val layer = PdfTextLayer(PageTextRecognizer { listOf(RecognizedLine(sample, Rect(12, 12, 350, 54))) },
            SystemScanFonts(fontDir))
        decode(file("scan_flat.png")).useBitmap { bitmap ->
            PDDocument.load(source).use { pdf ->
                layer.openFonts(pdf).use { fonts ->
                    for (char in sample) coverage.put(char.toString(), fonts.fontFor(char.code)?.name ?: JSONObject.NULL)
                    val result = layer.append(pdf, pdf.getPage(0), fonts, layer.recognize(bitmap), bitmap.width, bitmap.height)
                    details.put("unsupported_characters", result.unsupported)
                    details.put("added_line_count", result.lines)
                    details.put("font_fallback_file_limit_reached", fonts.fileLimitReached)
                    fonts.finish()
                    pdf.save(out)
                }
            }
        }
        val fontNames = sortedSetOf<String>()
        val embedded = StringBuilder()
        val stripper = object : PDFTextStripper() {
            override fun processTextPosition(text: TextPosition) {
                val font = text.font
                if (font.isEmbedded && SUBSET_PREFIX.containsMatchIn(font.name)) {
                    fontNames += font.name
                    embedded.append(text.unicode.orEmpty())
                }
                super.processTextPosition(text)
            }
        }
        val extracted = PDDocument.load(out).use { stripper.getText(it) }
        val unsupported = details.getInt("unsupported_characters")
        details.put("extracted_text", extracted)
        details.put("contains_wen", '文' in extracted)
        details.put("embedded_subset_fonts", JSONArray(fontNames.toList()))
        details.put("embedded_character_count", embedded.length)
        details.put("can_embed_subset", embedded.isNotEmpty())
        val expected = sample.filterNot { coverage.isNull(it.toString()) }
        assertEquals("Unsupported count must agree with the measured font coverage", sample.length - expected.length, unsupported)
        assertEquals("Glyphs must survive save/reload in a real embedded subset", expected, embedded.toString())
        assertTrue("The device must provide at least one embeddable font for the sample", expected.isNotEmpty())
        assertEquals("Searchable text must match supported characters in order", expected, extracted.trimEnd('\r', '\n'))
    }

    @Test fun docScanImagesRequiresConfirmation() = s6Case("docScanImagesRequiresConfirmation", "scan_flat.png") {
        // Do not call doc_scan here: image paths skip the camera but not the user confirmation UI.
        assumeTrue("doc_scan images requires interactive corner confirmation; not invoked", false)
    }
}

private val HAN = Regex("[一-鿿]")
private val SUBSET_PREFIX = Regex("^[A-Z]{6}\\+")
private const val ORIGINAL_ORDER_ID = "1234567890123456"
private const val OFFICE_REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

private fun s6Case(name: String, vararg fixtures: String, run: suspend S6Case.() -> Unit) {
    val test = S6Case()
    var failure: Throwable? = null
    try {
        test.prepare(fixtures)
        runBlocking { test.run() }
    } catch (error: Throwable) {
        failure = error
        when (error) {
            is AssumptionViolatedException -> test.details.put("skipped", true).put("reason", error.message)
            else -> test.details.put("error", error.stackTraceToString())
        }
        throw error
    } finally {
        try {
            test.writeResult(name, failure == null)
        } catch (reportError: Throwable) {
            if (failure == null) throw reportError else failure.addSuppressed(reportError)
        }
    }
}

private class S6Case {
    val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val root = File(context.filesDir, "agent-files")
    private val results = File(context.filesDir, "s6-device-results")
    private lateinit var runDir: File
    val details = JSONObject()
    private val calls = JSONArray().also { details.put("tool_calls", it) }
    private val tools by lazy {
        EntryPointAccessors.fromApplication(context, VideoStudioEntryPoint::class.java)
            .hostTools().definitions().associateBy { it.name }
    }

    fun prepare(fixtures: Array<out String>) {
        assertTrue("Cannot create workspace $root", root.isDirectory || root.mkdirs())
        var millis = System.currentTimeMillis()
        while (true) {
            runDir = File(root, "s6-run-$millis")
            if (runDir.mkdir()) break
            assertTrue("Cannot create $runDir", runDir.exists())
            millis++ // mkdir is atomic, including when cases start in the same millisecond.
        }
        details.put("run_dir", runDir.absolutePath)
        val hashes = JSONObject().also { details.put("fixture_sha256", it) }
        for (name in fixtures) {
            val original = File(root, "s6-fixtures/$name")
            assertTrue("Missing read-only fixture $original", original.isFile)
            val sha = original.sha256()
            hashes.put(name, sha)
            assertEquals(sha, original.copyTo(file(name), overwrite = false).sha256())
        }
    }

    fun file(name: String) = File(runDir, name)
    fun File.workspacePath(): String = relativeTo(root).invariantSeparatorsPath

    suspend fun call(tool: String, file: File, vararg args: Pair<String, Any>): String =
        execute(tool, json("path" to file.workspacePath(), *args))

    suspend fun body(tool: String, file: File): String {
        val response = call(tool, file)
        assertTrue("Fixture text must fit in one response", response.lineSequence().first().endsWith("eof=true"))
        return response.substringAfter('\n')
    }

    private suspend fun execute(tool: String, args: JSONObject): String {
        val entry = json("tool" to tool, "arguments" to args)
        calls.put(entry)
        val result = tools.getValue(tool).executor.execute(args.toString())
        entry.put("is_error", result.isError).put("content", result.content)
        assertFalse("$tool failed: ${result.content}", result.isError)
        return result.content
    }

    suspend fun verifyingUndo(file: File, original: String, editResult: String, key: String, verify: suspend () -> Unit) {
        val token = editResult.lineSequence().single { it.startsWith("undo_token=") }.substringAfter('=')
        val hashes = json("original_sha256" to original).also { details.put(key, it) }
        var failure: Throwable? = null
        try {
            val changed = file.sha256()
            hashes.put("edited_sha256", changed)
            assertNotEquals("Tool did not change file bytes", original, changed)
            verify()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                execute("audit_undo", json("undo_token" to token))
                val restored = file.sha256()
                details.getJSONObject(key).put("restored_sha256", restored)
                assertEquals("Undo did not restore the original bytes", original, restored)
            } catch (undoError: Throwable) {
                details.put("${key}_error", undoError.stackTraceToString())
                if (failure == null) throw undoError else failure.addSuppressed(undoError)
            }
        }
    }

    fun openCv(): DocumentImageProcessor {
        val ready = try {
            OpenCVLoader.initLocal()
        } catch (error: LinkageError) {
            details.put("opencv_init_exception", error.toString())
            false
        } catch (error: RuntimeException) {
            details.put("opencv_init_exception", error.toString())
            false
        }
        details.put("opencv_initialized", ready)
        if (!ready) details.put("opencv_error_code", "OPENCV_INIT_FAILED")
        assertTrue("OPENCV_INIT_FAILED", ready)
        return OpenCvDocumentImageProcessor()
    }

    fun savePng(label: String, bitmap: Bitmap): String {
        ensureResultsDir()
        val file = File(results, "${runDir.name}-$label.png")
        file.outputStream().use { assertTrue("PNG compression failed", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return file.name
    }

    fun writeResult(name: String, passed: Boolean) {
        ensureResultsDir()
        File(results, "$name.json").writeText(json("test" to name, "passed" to passed, "details" to details).toString(2))
    }

    private fun ensureResultsDir() {
        assertTrue("Cannot create results directory $results", results.isDirectory || results.mkdirs())
    }
}

private fun json(vararg pairs: Pair<String, Any?>) = JSONObject(pairs.toMap())
private fun tsv(response: String) = response.substringAfter('\n').split('\n').map { it.split('\t') }
private fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) }
private fun File.sha256() = readBytes().sha256()
private fun zipPart(file: File, name: String): ByteArray? = ZipFile(file).use { zip ->
    zip.getEntry(name)?.let { zip.getInputStream(it).use { stream -> stream.readBytes() } }
}
private fun zipHashes(file: File, select: (String) -> Boolean): Map<String, String> = ZipFile(file).use { zip ->
    zip.entries().asSequence().filter { !it.isDirectory && select(it.name) }.associate { entry ->
        entry.name to zip.getInputStream(entry).use { it.readBytes().sha256() }
    }
}

// The fixture has a single, non-nested table; compare its raw markup, not only its visible contents.
private fun wordTables(file: File): List<String> = Regex("<w:tbl(?=[\\s>]).*?</w:tbl>", RegexOption.DOT_MATCHES_ALL)
    .findAll(requireNotNull(zipPart(file, "word/document.xml")).toString(Charsets.UTF_8)).map { it.value }.toList()
private fun xmlPart(file: File, name: String): Element {
    val xml = requireNotNull(zipPart(file, name)).toString(Charsets.UTF_8)
    require("<!DOCTYPE" !in xml) { "OOXML fixture parts must not have a DOCTYPE: $name" }
    return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(org.xml.sax.InputSource(xml.reader())).documentElement
}
private fun Element.elements(tag: String): List<Element> = getElementsByTagNameNS("*", tag).let { nodes ->
    List(nodes.length) { nodes.item(it) as Element }
}
private fun worksheetPart(file: File, name: String): String {
    val id = xmlPart(file, "xl/workbook.xml").elements("sheet").single { it.getAttribute("name") == name }
        .getAttributeNS(OFFICE_REL_NS, "id")
    val target = xmlPart(file, "xl/_rels/workbook.xml.rels").elements("Relationship")
        .single { it.getAttribute("Id") == id }.getAttribute("Target")
    return if (target.startsWith('/')) target.removePrefix("/") else "xl/$target"
}

private fun decode(file: File): Bitmap = requireNotNull(BitmapFactory.decodeFile(file.path,
    BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })) { "Cannot decode $file" }
private inline fun <T> Bitmap.useBitmap(block: (Bitmap) -> T): T = try { block(this) } finally { recycle() }
private fun ScanQuad.areaRatio(bitmap: Bitmap): Double = abs(points.indices.sumOf { i ->
    val a = points[i]
    val b = points[(i + 1) % points.size]
    a.x.toDouble() * b.y - b.x.toDouble() * a.y
}) / (2.0 * bitmap.width * bitmap.height)

private fun imagePdf(image: File, out: File) = decode(image).useBitmap { bitmap ->
    PDDocument().use { pdf ->
        val page = PDPage(PDRectangle.A4).also(pdf::addPage)
        val height = (bitmap.width * page.mediaBox.height / page.mediaBox.width).toInt()
        val scaled = Bitmap.createScaledBitmap(bitmap, bitmap.width, height, true)
        try {
            val xObject = LosslessFactory.createFromImage(pdf, scaled)
            PDPageContentStream(pdf, page).use {
                it.drawImage(xObject, 0f, 0f, page.mediaBox.width, page.mediaBox.height)
            }
            pdf.save(out)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }
}

private fun pdfText(file: File): String = PDDocument.load(file).use { PDFTextStripper().getText(it) }
private fun renderPdf(file: File): Bitmap {
    val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    val renderer = try { PdfRenderer(fd) } catch (error: Throwable) { fd.close(); throw error }
    return renderer.use {
        assertEquals(1, it.pageCount)
        it.openPage(0).use { page ->
            Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888).also { bitmap ->
                try {
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                } catch (error: Throwable) {
                    bitmap.recycle()
                    throw error
                }
            }
        }
    }
}

private fun pixelDifference(before: Bitmap, after: Bitmap): Double {
    assertEquals(before.width, after.width)
    assertEquals(before.height, after.height)
    val a = IntArray(before.width)
    val b = IntArray(after.width)
    var changed = 0L
    for (y in 0 until before.height) {
        before.getPixels(a, 0, a.size, 0, y, a.size, 1)
        after.getPixels(b, 0, b.size, 0, y, b.size, 1)
        for (i in a.indices) if (a[i] != b[i]) changed++
    }
    return changed.toDouble() / (before.width.toLong() * before.height)
}
