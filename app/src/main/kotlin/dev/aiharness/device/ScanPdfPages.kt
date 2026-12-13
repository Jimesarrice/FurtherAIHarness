package dev.aiharness.device

import android.graphics.Bitmap
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

internal fun scanPreview(bitmap: Bitmap, maxEdge: Int = 1200): ByteArray {
    val scale = minOf(1.0, maxEdge.toDouble() / maxOf(bitmap.width, bitmap.height))
    val small = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1),
        (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
    try {
        return ByteArrayOutputStream().use { bytes ->
            check(small.compress(Bitmap.CompressFormat.JPEG, 85, bytes)) { "SCAN_PREVIEW_FAILED：无法生成预览" }
            bytes.toByteArray()
        }
    } finally { if (small !== bitmap) small.recycle() }
}

internal fun addScanImage(doc: PDDocument, bitmap: Bitmap, enhance: ScanEnhance, fixedA4: Boolean = false): PDPage {
    val (w, h) = if (fixedA4) {
        if (bitmap.height >= bitmap.width) 595f to 842f else 842f to 595f
    } else scanPageSize(bitmap.width, bitmap.height)
    val image = if (enhance == ScanEnhance.BW) LosslessFactory.createFromImage(doc, bitmap)
        else JPEGFactory.createFromImage(doc, bitmap, .85f)
    val page = PDPage(PDRectangle(w, h)).also(doc::addPage)
    PDPageContentStream(doc, page).use { it.drawImage(image, 0f, 0f, w, h) }
    return page
}
