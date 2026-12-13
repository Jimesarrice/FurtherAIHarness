package dev.aiharness.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.fontbox.ttf.TrueTypeCollection
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.text.PDFTextStripper
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScanPdfLayerTest {
    @get:Rule val temp = TemporaryFolder()

    private inner class Env {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = temp.newFolder()
        val fs = SafeFileSystem(root)
        val files = FileOperations(fs)
        val source = File(root, "source.pdf")
        val dest = File(root, "output.pdf")
        val rendered = mutableListOf<Int>()
        val bitmaps = mutableListOf<Bitmap>()
        val tool = PdfOcrLayerTool(context, fs, files, PdfTextLayer(PageTextRecognizer {
            listOf(RecognizedLine("Latin 123 中文", Rect(10, 10, 160, 30)))
        }, ScanFontProvider {
            ScanFontSession { cp -> PDType1Font.HELVETICA.takeIf { it.canEncode(cp) } }
        }), ScanPdfRenderer {
            object : ScanPdfPages {
                override fun render(index: Int) = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888).also {
                    rendered += index; bitmaps += it
                }
                override fun close() = Unit
            }
        })

        suspend fun run(pages: String = "") = tool.definition.executor.execute(buildJsonObject {
            put("path", source.path); put("destination", dest.path); put("pages", pages)
        }.toString())

        fun create(count: Int = 2, encrypted: Boolean = false) = PDDocument().use { doc ->
            repeat(count) { index ->
                val page = PDPage().also(doc::addPage)
                if (index < 2) PDPageContentStream(doc, page).use { stream ->
                    if (index == 0) { stream.addRect(10f, 10f, 30f, 20f); stream.fill() }
                    else {
                        stream.beginText(); stream.setFont(PDType1Font.HELVETICA, 12f)
                        stream.newLineAtOffset(20f, 80f); stream.showText("Existing text"); stream.endText()
                    }
                }
            }
            if (encrypted) doc.protect(StandardProtectionPolicy("owner", "password", AccessPermission()))
            doc.save(source)
        }
    }

    @Test fun appendsInvisibleSearchableTextAndPreservesOriginalStreams() = runTest {
        val e = Env(); e.create()
        val original = e.source.readBytes()
        val streams = PDDocument.load(e.source).use { doc -> doc.pages.map { it.contents.readBytes() } }
        val result = e.run()
        assertFalse(result.isError, result.content)
        assertEquals(listOf(0), e.rendered)
        assertTrue(e.bitmaps.all { it.isRecycled })
        assertEquals(listOf("application/pdf"), result.media.map { it.mimeType }, "OCR 结果须带 PDF 入口")
        assertEquals(e.dest.canonicalFile, java.io.File(result.media.single().path).canonicalFile)
        assertContains(result.content, "ocr_pages=1")
        assertContains(result.content, "skipped_existing_text_pages=2")
        assertContains(result.content, "unsupported_characters=2")
        assertContentEquals(original, e.source.readBytes())
        PDDocument.load(e.dest).use { doc ->
            assertEquals(2, doc.numberOfPages)
            val text = PDFTextStripper().getText(doc)
            assertContains(text, "Latin 123")
            assertContains(text, "Existing text")
            val first = doc.getPage(0).contentStreams.asSequence().map { it.createInputStream().use { input -> input.readBytes() } }.toList()
            assertTrue(first.any { it.contentEquals(streams[0]) })
            assertContains(first.last().decodeToString(), "3 Tr")
            assertContentEquals(streams[1], doc.getPage(1).contents.readBytes())
        }
        val created = e.dest.readBytes()
        assertTrue(e.run().isError)
        assertContentEquals(created, e.dest.readBytes())
        assertFalse(e.files.restoreToken(result.content.substringAfter("undo_token=")).isError)
        assertFalse(e.dest.exists())
    }

    @Test fun scanPagesKeepChosenOrderStandardSizeAndSearchableText() = runTest {
        PDFBoxResourceLoader.init(ApplicationProvider.getApplicationContext<Context>())
        val out = temp.newFile()
        val layer = PdfTextLayer(PageTextRecognizer { bitmap ->
            val orientation = if (bitmap.width > bitmap.height) "Landscape" else "Portrait"
            listOf(RecognizedLine(orientation, Rect(2, 2, 36, 12)))
        }, ScanFontProvider { ScanFontSession { PDType1Font.HELVETICA } })
        PDDocument().use { document ->
            layer.openFonts(document).use { fonts ->
                for ((w, h) in listOf(60 to 40, 32 to 60)) {
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    try {
                        val page = addScanImage(document, bitmap, ScanEnhance.BW, fixedA4 = true)
                        val result = layer.append(document, page, fonts, layer.recognize(bitmap), w, h)
                        assertEquals(1, result.lines)
                    } finally { bitmap.recycle() }
                }
                fonts.finish()
                document.save(out)
            }
        }
        PDDocument.load(out).use { document ->
            assertEquals(listOf(842f to 595f, 595f to 842f),
                document.pages.map { it.mediaBox.width to it.mediaBox.height })
            assertEquals(listOf("Landscape", "Portrait"), PDFTextStripper().getText(document).trim().lines())
        }
    }

    @Test fun rejectsEncryptedAndDoesNotRender() = runTest {
        val e = Env(); e.create(encrypted = true)
        val result = e.run()
        assertTrue(result.isError)
        assertContains(result.content, "PDF_ENCRYPTED")
        assertTrue(e.rendered.isEmpty())
        assertFalse(e.dest.exists())
    }

    @Test fun rejectsOutOfBoundsAndMoreThanFiftyPagesBeforeRendering() = runTest {
        val e = Env(); e.create(count = 51)
        assertTrue(e.run("52").isError)
        assertTrue(e.run("1-51").isError)
        assertTrue(e.run().isError)
        assertTrue(e.rendered.isEmpty())
        assertFalse(e.dest.exists())
    }

    @Test fun keepsBothUnicodeAliasesOfTheSameGlyphSearchable() {
        val file = File("C:/Windows/Fonts/msyh.ttc")
        org.junit.Assume.assumeTrue("Requires Microsoft YaHei", file.isFile)
        PDFBoxResourceLoader.init(ApplicationProvider.getApplicationContext<Context>())
        val expected = "文\u2f00\u31d0档"
        val out = temp.newFile()
        TrueTypeCollection(file).use { collection ->
            PDDocument().use { doc ->
                val ttf = checkNotNull(collection.getFontByName("MicrosoftYaHei"))
                val cmap = ttf.unicodeCmapLookup
                val gid = cmap.getGlyphId(0x2f00)
                org.junit.Assume.assumeTrue("Requires the YaHei cmap alias", gid != 0 && gid == cmap.getGlyphId(0x31d0))
                val font = PDType0Font.load(doc, ttf, true)
                val layer = PdfTextLayer(PageTextRecognizer { emptyList() }, ScanFontProvider { ScanFontSession { font } })
                val page = PDPage().also(doc::addPage)
                layer.openFonts(doc).use { fonts ->
                    val result = layer.append(doc, page, fonts,
                        listOf(RecognizedLine(expected, Rect(12, 12, 350, 54))), 400, 400)
                    assertEquals(1, result.lines)
                    assertEquals(0, result.unsupported)
                    fonts.finish()
                    doc.save(out)
                }
            }
        }
        assertEquals(expected, PDDocument.load(out).use { PDFTextStripper().getText(it).trimEnd('\r', '\n') })
    }

    @Test fun fallsBackPerCodePointAndReusesEmbeddedFontsAcrossPages() {
        val directory = File("C:/Windows/Fonts")
        val yaHei = File(directory, "msyh.ttc")
        val simSun = File(directory, "SimsunExtG.ttf")
        org.junit.Assume.assumeTrue("Requires Microsoft YaHei and SimSun-ExtG", yaHei.isFile && simSun.isFile)
        PDFBoxResourceLoader.init(ApplicationProvider.getApplicationContext<Context>())
        val layer = PdfTextLayer(PageTextRecognizer { emptyList() }, SystemScanFonts { listOf(yaHei, simSun) })
        val rare = String(Character.toChars(0x30000))
        val expected = "文${rare}档A0文"
        val out = temp.newFile()
        PDDocument().use { doc ->
            layer.openFonts(doc).use { fonts ->
                val hanFont = assertIs<PDType0Font>(fonts.fontFor('文'.code))
                val rareFont = assertIs<PDType0Font>(fonts.fontFor(0x30000))
                assertNotSame(hanFont, rareFont)
                assertSame(hanFont, fonts.fontFor('档'.code))
                assertSame(rareFont, fonts.fontFor(0x30000))
                assertNull(fonts.fontFor(0x10ffff))
                repeat(2) {
                    val page = PDPage().also(doc::addPage)
                    val result = layer.append(doc, page, fonts,
                        listOf(RecognizedLine("文${rare}\uDBFF\uDFFF档A0文", Rect(12, 12, 350, 54))), 400, 400)
                    assertEquals(TextLayerResult(lines = 1, unsupported = 1), result)
                }
                fonts.finish()
                doc.save(out)
            }
        }
        PDDocument.load(out).use { doc ->
            val text = PDFTextStripper().getText(doc).trimEnd('\r', '\n')
            assertEquals(listOf(expected, expected), text.lines())
            fun embeddedFonts(page: PDPage) = page.resources.fontNames.map { page.resources.getFont(it) }
                .filter { it.isEmbedded }.associateBy { it.name }
            val first = embeddedFonts(doc.getPage(0))
            val second = embeddedFonts(doc.getPage(1))
            assertEquals(2, first.size)
            assertEquals(first.keys, second.keys)
            for ((name, font) in first) assertSame(font.cosObject, second.getValue(name).cosObject)
        }
    }

    @Test fun systemFontProviderFallsBackToSearchableLatinWhenNoFontsAreAvailable() {
        val e = Env()
        PDDocument().use { doc ->
            SystemScanFonts(temp.newFolder()).open(doc).use { fonts ->
                assertTrue(checkNotNull(fonts.fontFor('A'.code)).canEncode('A'.code))
                assertTrue(checkNotNull(fonts.fontFor('0'.code)).canEncode('0'.code))
                assertNull(fonts.fontFor('中'.code))
            }
        }
    }
}
