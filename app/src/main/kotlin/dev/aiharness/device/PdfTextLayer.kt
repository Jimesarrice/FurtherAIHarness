package dev.aiharness.device

import android.graphics.Bitmap
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import com.tom_roush.pdfbox.util.Matrix
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class TextLayerResult(val lines: Int, val unsupported: Int)

internal class PdfTextLayer(private val recognizer: PageTextRecognizer, private val fonts: ScanFontProvider) {
    fun openFonts(document: PDDocument): Fonts = Fonts(document, fonts.open(document))

    class Fonts(document: PDDocument, session: ScanFontSession) : ScanFontSession by session {
        private val encoding = ScanTextEncoding(document)

        fun width(font: PDFont, text: String) = encoding.width(font, text)

        fun show(stream: PDPageContentStream, page: PDPage, font: PDFont, size: Float, text: String) =
            encoding.show(stream, page.resources, font, size, text)

        /** Subset once after all OCR pages have been appended, before saving. */
        fun finish() = encoding.finish()
    }

    suspend fun recognize(bitmap: Bitmap): List<RecognizedLine> = recognizer.recognize(bitmap).also {
        currentCoroutineContext().ensureActive()
    }

    /** Input boxes use the renderer's top-left origin and include the page's display rotation. */
    fun append(document: PDDocument, page: PDPage, fonts: Fonts,
               lines: List<RecognizedLine>, width: Int, height: Int): TextLayerResult {
        val crop = page.cropBox
        val rotation = ((page.rotation % 360) + 360) % 360
        val swap = rotation == 90 || rotation == 270
        val sx = (if (swap) crop.height else crop.width) / width
        val sy = (if (swap) crop.width else crop.height) / height
        var unsupported = 0
        val prepared = lines.mapNotNull { line ->
            val left = line.bounds.left.coerceIn(0, width)
            val right = line.bounds.right.coerceIn(0, width)
            val top = line.bounds.top.coerceIn(0, height)
            val bottom = line.bounds.bottom.coerceIn(0, height)
            if (left >= right || top >= bottom || line.text.isBlank()) return@mapNotNull null
            val runs = mutableListOf<Run>()
            var offset = 0
            while (offset < line.text.length) {
                val cp = line.text.codePointAt(offset)
                offset += Character.charCount(cp)
                val normalized = if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) 32 else cp
                val font = fonts.fontFor(normalized)
                if (font == null) {
                    // Do not leave a gap for omitted glyphs: PDF readers would insert a false word break.
                    unsupported++
                    continue
                }
                val run = runs.lastOrNull()?.takeIf { it.font === font } ?: Run(font).also(runs::add)
                run.text.appendCodePoint(normalized)
            }
            if (runs.isEmpty()) return@mapNotNull null
            for (run in runs) run.advance = fonts.width(run.font, run.text.toString()) / 1000f
            val advance = runs.sumOf { it.advance.toDouble() }.toFloat()
            if (advance <= 0f) return@mapNotNull null
            val fontSize = ((bottom - top) * sy).coerceAtLeast(.1f)
            val baseline = (bottom - (bottom - top) * .20f) * sy
            val fit = (right - left) * sx / advance
            PositionedLine(runs, left * sx, baseline, fontSize, fit)
        }
        if (prepared.isNotEmpty()) {
            // resetContext saves the original graphics state around the existing streams; their bytes are untouched.
            PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
                stream.beginText()
                stream.setRenderingMode(RenderingMode.NEITHER)
                for (line in prepared) {
                    var x = line.x
                    val y = line.y
                    val stretch = line.fit / line.fontSize
                    for (run in line.runs) {
                        val matrix = when (rotation) {
                            90 -> Matrix(0f, stretch, -1f, 0f, crop.lowerLeftX + y, crop.lowerLeftY + x)
                            180 -> Matrix(-stretch, 0f, 0f, -1f, crop.upperRightX - x, crop.lowerLeftY + y)
                            270 -> Matrix(0f, -stretch, 1f, 0f, crop.upperRightX - y, crop.upperRightY - x)
                            else -> Matrix(stretch, 0f, 0f, 1f, crop.lowerLeftX + x, crop.upperRightY - y)
                        }
                        stream.setTextMatrix(matrix)
                        fonts.show(stream, page, run.font, line.fontSize, run.text.toString())
                        x += run.advance * line.fit
                    }
                }
                stream.endText()
            }
        }
        return TextLayerResult(prepared.size, unsupported)
    }

    private class Run(val font: PDFont, val text: StringBuilder = StringBuilder(), var advance: Float = 0f)
    private data class PositionedLine(val runs: List<Run>, val x: Float, val y: Float, val fontSize: Float, val fit: Float)
}
