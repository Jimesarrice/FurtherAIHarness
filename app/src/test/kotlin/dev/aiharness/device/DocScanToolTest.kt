package dev.aiharness.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.agent.ToolInvoker
import java.io.File
import kotlin.test.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DocScanToolTest {
    @get:Rule val temp = TemporaryFolder()
    private val session = "test-chat"

    private inner class Env(io: CoroutineDispatcher, private val failCamera: Boolean = false, failOcr: Boolean = false) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = temp.newFolder()
        val external = temp.newFolder()
        val fs = SafeFileSystem(root, writableRoots = { listOf(external) })
        val files = FileOperations(fs)
        val dest = File(root, "scan.pdf")
        val broker = DocScanBroker()
        val photos = mutableListOf<File>()
        val decoded = mutableListOf<Bitmap>()
        val modes = mutableListOf<ScanEnhance>()
        val first = File(root, "portrait.jpg").apply { writeText("test image input") }
        val second = File(root, "landscape.jpg").apply { writeText("test image input") }
        val tool = DocScanTool(context, fs, files, broker, PdfTextLayer(PageTextRecognizer {
            if (failOcr) error("test recognition failure")
            listOf(RecognizedLine("Page 123", Rect(10, 10, 80, 30)))
        }, ScanFontProvider { ScanFontSession { PDType1Font.HELVETICA } }), ScanCamera { file ->
            photos += file
            assertEquals(File(context.cacheDir, "outgoing"), file.parentFile)
            file.writeText("test camera output")
            if (failCamera) error("test capture failure")
        }, object : DocumentImageProcessor {
            override fun detect(bitmap: Bitmap): ScanQuad? = null
            override fun process(bitmap: Bitmap, quad: ScanQuad, enhance: ScanEnhance): Bitmap = bitmap.also { modes += enhance }
        }, ScanImageDecoder { file ->
            val (w, h) = if (file == second) 200 to 100 else 100 to 141
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }.also(decoded::add)
        }, io)
        val images = """"images":["${first.name}","${second.name}"]"""
        suspend fun run(options: String = "\"pages\":1", id: String = session) = tool.definition.executor.executeWithContext(
            """{"destination":"scan.pdf",$options}""", ToolInvoker { _, _ -> error("no nested tools") }, ToolExecutionContext(sessionId = id),
        )
        fun answer(action: DocScanBroker.Action, mode: ScanEnhance? = null) {
            val pending = assertNotNull(broker.request.value)
            broker.respond(pending.id, DocScanBroker.Choice(action, pending.quad, mode ?: pending.enhance))
        }
        fun assertClean() {
            assertTrue(photos.none { it.exists() })
            assertTrue(decoded.all { it.isRecycled })
            assertTrue(root.listFiles().orEmpty().none { it.name.startsWith(".scan-pdf-") })
            assertNull(broker.request.value)
        }
    }

    @Test fun composesImagesWithPageSizesEncodingsSearchAndUndoWithoutOpeningCamera() = runTest {
        val e = Env(StandardTestDispatcher(testScheduler))
        e.broker.startUi(session)
        val result = async { e.run(e.images) }
        runCurrent()
        val first = assertNotNull(e.broker.request.value)
        assertFalse(first.camera)
        assertTrue(first.fallback)
        assertEquals(ScanQuad.inset(100, 141), first.quad)
        assertFalse(first.canFinish)
        assertFalse(e.dest.exists())
        e.answer(DocScanBroker.Action.NEXT)
        runCurrent()
        assertEquals(2, e.broker.request.value?.page)
        e.answer(DocScanBroker.Action.FINISH, ScanEnhance.BW)
        val output = result.await()
        assertFalse(output.isError, output.content)
        assertEquals(listOf("application/pdf"), output.media.map { it.mimeType }, "扫描结果须带 PDF 入口")
        assertEquals(e.dest.canonicalFile, java.io.File(output.media.single().path).canonicalFile)
        assertFalse(output.media.single().sessionOwned)
        assertTrue(e.photos.isEmpty())
        assertEquals(listOf(ScanEnhance.COLOR, ScanEnhance.BW), e.modes)
        e.assertClean()
        PDDocument.load(e.dest).use { doc ->
            assertEquals(2, doc.numberOfPages)
            assertEquals(595f, doc.getPage(0).mediaBox.width)
            assertEquals(842f, doc.getPage(0).mediaBox.height)
            assertEquals(842f, doc.getPage(1).mediaBox.width)
            assertEquals(421f, doc.getPage(1).mediaBox.height)
            for ((index, filter) in listOf(COSName.DCT_DECODE, COSName.FLATE_DECODE).withIndex()) {
                val resources = doc.getPage(index).resources
                val image = assertIs<PDImageXObject>(resources.getXObject(resources.xObjectNames.single()))
                assertEquals(filter, image.cosObject.getDictionaryObject(COSName.FILTER))
            }
            assertEquals(2, Regex("Page 123").findAll(PDFTextStripper().getText(doc)).count())
        }
        val bytes = e.dest.readBytes()
        assertTrue(e.run(e.images).isError)
        assertContentEquals(bytes, e.dest.readBytes())
        assertFalse(e.files.restoreToken(output.content.substringAfter("undo_token=")).isError)
        assertFalse(e.dest.exists())
    }

    @Test fun cleansCameraPhotosAfterRetakeAndSuccessfulFinishEvenWhenOcrFails() = runTest {
        val e = Env(StandardTestDispatcher(testScheduler), failOcr = true)
        e.broker.startUi(session)
        val result = async { e.run("\"pages\":2") }
        runCurrent()
        assertTrue(e.broker.request.value?.camera == true)
        e.answer(DocScanBroker.Action.RETAKE)
        runCurrent()
        assertEquals(1, e.broker.request.value?.page)
        e.answer(DocScanBroker.Action.FINISH)
        val output = result.await()
        assertFalse(output.isError, output.content)
        assertContains(output.content, "ocr_failed_pages=1")
        PDDocument.load(e.dest).use { doc ->
            assertEquals(1, doc.numberOfPages)
            assertTrue(PDFTextStripper().getText(doc).isBlank())
            assertEquals(1, doc.getPage(0).resources.xObjectNames.count())
        }
        assertEquals(2, e.photos.size)
        e.assertClean()
    }

    @Test fun deletesPartialCameraOutputOnCaptureFailure() = runTest {
        val e = Env(StandardTestDispatcher(testScheduler), failCamera = true)
        e.broker.startUi(session)
        val output = e.run()
        assertTrue(output.isError)
        assertContains(output.content, "test capture failure")
        assertEquals(1, e.photos.size)
        assertFalse(e.dest.exists())
        e.assertClean()
    }

    @Test fun cancelAndDetachDiscardTheWholeScan() = runTest {
        val e = Env(StandardTestDispatcher(testScheduler))
        for (detach in listOf(false, true)) {
            e.broker.startUi(session)
            val result = async { e.run("\"pages\":2") }
            runCurrent()
            e.answer(DocScanBroker.Action.NEXT)
            runCurrent()
            val review = assertNotNull(e.broker.request.value)
            assertEquals(2, review.page)
            if (detach) e.broker.detachUi(session) else e.broker.respond(review.id, null)
            val output = result.await()
            assertTrue(output.isError)
            assertContains(output.content, "SCAN_CANCELLED")
            assertFalse(e.dest.exists())
            e.assertClean()
        }
    }

    @Test fun rejectsMissingOrWrongChatAndNonWorkspaceImages() = runTest {
        val e = Env(StandardTestDispatcher(testScheduler))
        assertContains(assertNotNull(e.tool.definition.preflight?.invoke()).content, "CHAT_UI_REQUIRED")
        assertContains(e.run().content, "CHAT_UI_REQUIRED")
        e.broker.startUi(session)
        assertContains(e.run(id = "other-chat").content, "CHAT_UI_REQUIRED")
        val outside = File(e.external, "external.jpg").apply { writeText("outside workspace") }
        val args = """"images":["${outside.invariantSeparatorsPath}"]"""
        assertContains(e.run(args).content, "SCAN_IMAGE_REQUIRED")
        assertTrue(e.photos.isEmpty())
        assertFalse(e.dest.exists())
        e.assertClean()
    }
}
