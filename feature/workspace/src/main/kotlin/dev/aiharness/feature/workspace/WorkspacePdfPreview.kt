package dev.aiharness.feature.workspace

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import kotlinx.coroutines.CancellationException

internal const val MAX_PDF_BYTES = 80L * 1024 * 1024
internal const val MAX_PDF_PIXELS = 5_000_000L
internal const val MAX_PDF_RENDER_SIDE = 2400

internal data class PdfPageInfo(val count: Int)
internal data class PdfPage(val index: Int, val bitmap: ImageBitmap, val pageCount: Int)

/** Converts renderer OOM into the same controlled limit result as bitmap allocation. */
internal inline fun <T> guardedPdfRender(closeRenderer: () -> Unit, block: () -> T): T = try {
    block()
} catch (_: OutOfMemoryError) {
    closeRenderer()
    throw PreviewException(PreviewFailure.LIMIT)
}

internal class WorkspacePdfRenderer(private val source: WorkspacePreviewSource) : AutoCloseable {
    private var descriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null

    @Synchronized
    fun open(): PdfPageInfo {
        closeRenderer()
        val file = source.open(MAX_PDF_BYTES)
        try {
            descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(requireNotNull(descriptor))
            if (renderer!!.pageCount !in 1..10000) throw PreviewException(PreviewFailure.LIMIT)
            return PdfPageInfo(renderer!!.pageCount)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PreviewException) {
            closeRenderer()
            throw e
        } catch (_: OutOfMemoryError) {
            closeRenderer()
            throw PreviewException(PreviewFailure.LIMIT)
        } catch (_: Exception) {
            closeRenderer()
            throw PreviewException(PreviewFailure.INVALID)
        }
    }

    @Synchronized
    fun render(index: Int): PdfPage {
        val current = renderer ?: throw PreviewException(PreviewFailure.UNAVAILABLE)
        if (index !in 0 until current.pageCount) throw PreviewException(PreviewFailure.INVALID)
        source.verify()
        val page = try {
            current.openPage(index)
        } catch (_: Exception) {
            throw PreviewException(PreviewFailure.INVALID)
        }
        var bitmap: Bitmap? = null
        try {
            return guardedPdfRender(::closeRenderer) {
                val scale = minOf(
                    MAX_PDF_RENDER_SIDE.toDouble() / page.width,
                    MAX_PDF_RENDER_SIDE.toDouble() / page.height,
                    kotlin.math.sqrt(MAX_PDF_PIXELS.toDouble() / (page.width.toLong() * page.height.toLong())),
                ).coerceAtMost(4.0).coerceAtLeast(0.01)
                val width = (page.width * scale).toInt().coerceIn(1, MAX_PDF_RENDER_SIDE)
                val height = (page.height * scale).toInt().coerceIn(1, MAX_PDF_RENDER_SIDE)
                if (width.toLong() * height > MAX_PDF_PIXELS) throw PreviewException(PreviewFailure.LIMIT)
                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap!!.eraseColor(android.graphics.Color.WHITE)
                // PdfRenderer.Page.render may allocate internally and throw OOM after createBitmap.
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                source.verify()
                PdfPage(index, bitmap!!.asImageBitmap(), current.pageCount)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PreviewException) {
            bitmap?.recycle()
            throw e
        } catch (_: Exception) {
            bitmap?.recycle()
            throw PreviewException(PreviewFailure.INVALID)
        } finally {
            page.close()
        }
    }

    override fun close() { closeRenderer() }

    private fun closeRenderer() {
        renderer?.close()
        renderer = null
        descriptor?.close()
        descriptor = null
        source.close()
    }
}
