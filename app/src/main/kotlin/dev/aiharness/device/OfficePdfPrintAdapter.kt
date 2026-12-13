package dev.aiharness.device

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The spooler gets a private snapshot, not a path or a FileProvider grant to the source. */
internal class OfficePdfPrintAdapter private constructor(
    private val source: File,
    private val name: String,
    private val pageCount: Int,
) : PrintDocumentAdapter() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onLayout(old: PrintAttributes?, new: PrintAttributes?, signal: CancellationSignal, callback: LayoutResultCallback, extras: android.os.Bundle?) {
        if (signal.isCanceled) callback.onLayoutCancelled()
        else callback.onLayoutFinished(
            PrintDocumentInfo.Builder(name).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).setPageCount(pageCount).build(),
            old != new,
        )
    }

    override fun onWrite(pages: Array<out PageRange>, destination: ParcelFileDescriptor, signal: CancellationSignal, callback: WriteResultCallback) {
        scope.launch {
            val ranges = runCatching {
                withContext(Dispatchers.IO) {
                    ParcelFileDescriptor.AutoCloseOutputStream(destination).use { output ->
                        if (signal.isCanceled) emptyArray() else write(pages, output) { signal.isCanceled }
                    }
                }
            }
            when {
                signal.isCanceled -> callback.onWriteCancelled()
                ranges.isSuccess -> callback.onWriteFinished(ranges.getOrThrow())
                else -> callback.onWriteFailed("未能生成打印页")
            }
        }
    }

    internal suspend fun write(pages: Array<out PageRange>, output: OutputStream, canceled: () -> Boolean): Array<PageRange> {
        val selected = (0 until pageCount).filter { index -> pages.any { index in it.start..it.end } }
        require(selected.isNotEmpty()) { "没有可打印页" }
        if (selected.size == pageCount) {
            source.inputStream().use { copyOfficeBytes(it, output) }
            return arrayOf(PageRange.ALL_PAGES)
        }
        load(source).use { original ->
            PDDocument(MemoryUsageSetting.setupTempFileOnly()).use { subset ->
                for (index in selected) {
                    if (canceled()) return emptyArray()
                    val page = original.getPage(index)
                    subset.importPage(page).apply {
                        resources = page.resources // Includes resources inherited from the page tree.
                        mediaBox = page.mediaBox
                        cropBox = page.cropBox
                        rotation = page.rotation
                    }
                }
                if (!canceled()) subset.save(output)
            }
        }
        val ranges = mutableListOf<PageRange>()
        for (page in selected) {
            val previous = ranges.lastOrNull()
            if (previous != null && page == previous.end + 1) ranges[ranges.lastIndex] = PageRange(previous.start, page)
            else ranges += PageRange(page, page)
        }
        return ranges.toTypedArray()
    }

    override fun onFinish() {
        scope.cancel()
        source.delete()
    }

    companion object {
        fun prepare(context: Context, source: File, name: String): OfficePdfPrintAdapter {
            PDFBoxResourceLoader.init(context.applicationContext)
            val count = load(source).use { doc ->
                require(!doc.isEncrypted && doc.numberOfPages in 1..200) { "仅支持未加密的 1 至 200 页 PDF" }
                doc.numberOfPages
            }
            return OfficePdfPrintAdapter(source, name, count)
        }

        private fun load(source: File) = PDDocument.load(source, MemoryUsageSetting.setupTempFileOnly())
    }
}
