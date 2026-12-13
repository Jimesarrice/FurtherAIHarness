package dev.aiharness.device

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalChatAttachmentsDeviceTest {
    @Test fun extractsBoundedDocumentAndRejectsPathsOutsideTheImporter() = runBlocking {
        withFixture { context ->
            val source = AppLocalChatModelSource(context, LocalModelStore(context), MobiInferRuntime(context))
            val imported = File(documentRoot(context), "chat-att-1700000000000-notes.txt")
            val text = "字".repeat(5_999) + "😀末"
            imported.writeText(text)
            assertEquals("字".repeat(5_999), source.analyzeAttachment(imported.path, false))
            assertEquals(text, imported.readText())
            assertNull(source.analyzeAttachment(imported.path, true))
            assertNull(source.analyzeAttachment(imported.name, false))
            assertNull(source.analyzeAttachment("file://${imported.path}", false))
            assertNull(source.analyzeAttachment("${imported.parent}/../${imported.parentFile!!.name}/${imported.name}", false))

            val outside = File(context.cacheDir, imported.name).apply { writeText("outside") }
            assertNull(source.analyzeAttachment(outside.path, false))
            val notAnImport = File(documentRoot(context), "other.txt").apply { writeText("not imported") }
            assertNull(source.analyzeAttachment(notAnImport.path, false))
            val linked = File(documentRoot(context), importName("linked.txt"))
            Files.createSymbolicLink(linked.toPath(), outside.toPath())
            assertNull(source.analyzeAttachment(linked.path, false))
            val hardLinked = File(documentRoot(context), importName("hard-linked.txt"))
            Files.createLink(hardLinked.toPath(), outside.toPath())
            assertNull(source.analyzeAttachment(hardLinked.path, false))

            val oversized = File(documentRoot(context), importName("oversized.txt"))
            RandomAccessFile(oversized, "rw").use { it.setLength(20L * 1024 * 1024 + 1) }
            assertNull(source.analyzeAttachment(oversized.path, false))
            val foreignRoot = File(context.cacheDir, "chat-attachments-sibling").apply { mkdir() }
            val foreignFile = File(foreignRoot, importName("foreign.txt")).apply { writeText("outside") }
            val root = documentRoot(context)
            Files.move(root.toPath(), File(context.cacheDir, "original-root").toPath())
            Files.createSymbolicLink(root.toPath(), foreignRoot.toPath())
            assertNull(source.analyzeAttachment(File(root, foreignFile.name).path, false))
            assertNoTemporaryAttachments(context)
        }
    }

    @Test fun recognizesAnImportedPhotoAndScannedPdfLocally() = runBlocking {
        withFixture { context ->
            val source = AppLocalChatModelSource(context, LocalModelStore(context), MobiInferRuntime(context))
            val image = File(mediaRoot(context), importName("photo.png"))
            val pdfFile = File(documentRoot(context), importName("scan.pdf"))
            val bitmap = Bitmap.createBitmap(1000, 240, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.WHITE)
                Canvas(bitmap).drawText("LOCAL OCR 2026", 40f, 150f, Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 80f })
                image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                val pdf = PdfDocument()
                try {
                    val page = pdf.startPage(PdfDocument.PageInfo.Builder(bitmap.width, bitmap.height, 1).create())
                    page.canvas.drawBitmap(bitmap, 0f, 0f, null)
                    pdf.finishPage(page)
                    pdfFile.outputStream().use { pdf.writeTo(it) }
                } finally {
                    pdf.close()
                }
            } finally {
                bitmap.recycle()
            }
            assertTrue(source.analyzeAttachment(image.path, true).orEmpty().contains("2026"))
            assertTrue(source.analyzeAttachment(pdfFile.path, false).orEmpty().contains("LOCAL OCR 2026"))
            assertNoTemporaryAttachments(context)
        }
    }

    @Test fun visionUsesAnOrientedBoundedCopyAndReloadsAReplacedProjector() = runBlocking {
        withFixture { context ->
            val store = LocalModelStore(context)
            val name = "vision-fixture.gguf"
            writeModel(File(store.modelsDir, name))
            val projector = File(context.filesDir, "projector.gguf").apply { writeText("v1") }
            val image = File(mediaRoot(context), importName("photo.jpg"))
            writeOrientedPhoto(image)

            val configured = mutableListOf<String?>()
            val unloads = mutableListOf<String?>()
            val preparedPaths = mutableListOf<File>()
            val active = CompletableDeferred<Unit>()
            var stopCalls = 0
            val attachments = LocalChatAttachments(context, LocalDocumentParser(context)) { error("Vision does not require OCR") }
            val source = AppLocalChatModelSource(context, store, MobiInferRuntime(context), attachments,
                projectorFor = { fileName -> projector.takeIf { fileName == name } }) { config ->
                configured += config.mmprojPath
                val engine = object : CompletionEngine {
                    override val id = "fixture"
                    override fun stream(request: GenerateRequest) = flow {
                        if (config.mmprojPath != null) {
                            val prepared = File(request.imagePaths.single())
                            assertFalse(prepared == image)
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(prepared.path, bounds)
                            assertEquals(768, bounds.outWidth)
                            assertEquals(1536, bounds.outHeight)
                            preparedPaths += prepared
                            if (request.sessionId == "cancel") {
                                active.complete(Unit)
                                awaitCancellation()
                            }
                        }
                        emit(StreamChunk.TextDelta(0, "ok"))
                    }
                    override suspend fun stop() { stopCalls++ }
                }
                AppLocalChatModelSource.DenseBackend(engine, { true }, { unloads += config.mmprojPath })
            }
            assertTrue(source.supportsVision(name))
            assertFalse(source.supportsVision(Qwen4MobiModel.NAME))
            val plain = GenerateRequest(name, listOf(ChatMessage(Role.USER, "fixture")))
            val vision = plain.copy(imagePaths = listOf(image.path))
            val title = checkNotNull(source.createTitleEngine(name, 8192))
            try { title.stream(plain).toList() } finally { source.releaseEngine(title) }
            assertEquals(listOf<String?>(null), configured)
            val chat = source.createEngine(name)
            try {
                chat.stream(plain).toList()
                assertEquals(listOf<String?>(null, null), configured)
                val rejected = chat.stream(vision.copy(imagePaths = listOf(image.path, projector.path))).toList()
                assertTrue(rejected.first() is StreamChunk.Error)
                assertEquals(listOf<String?>(null, null), configured)
                assertNoTemporaryAttachments(context)

                repeat(2) { chat.stream(vision).toList() }
                assertEquals(listOf(null, null, projector.path), configured)
                assertTrue(preparedPaths.all { !it.exists() })

                val replacement = File(projector.parentFile, "replacement").apply { writeText("v2") }
                val originalModified = Files.getLastModifiedTime(projector.toPath())
                Files.setLastModifiedTime(replacement.toPath(), originalModified)
                Files.move(replacement.toPath(), projector.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                assertEquals(originalModified, Files.getLastModifiedTime(projector.toPath()))
                val job = launch { chat.stream(vision.copy(sessionId = "cancel")).toList() }
                try {
                    withTimeout(15_000L) { active.await() }
                    assertTrue(preparedPaths.last().isFile)
                    chat.stop()
                } finally {
                    job.cancelAndJoin()
                }
                assertEquals(1, stopCalls)
                assertEquals(listOf(null, null, projector.path, projector.path), configured)
                assertTrue(preparedPaths.all { !it.exists() })
                chat.stream(plain).toList()
                assertEquals(listOf(null, null, projector.path, projector.path), unloads)
                assertNoTemporaryAttachments(context)
            } finally {
                source.releaseEngine(chat)
                source.unloadForMeeting()
            }
        }
    }

    private suspend fun withFixture(block: suspend (Context) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(target.cacheDir.toPath(), "local-chat-test-").toFile()
        val context = object : ContextWrapper(target) {
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        }
        try {
            block(context)
        } finally {
            // Files.walk does not follow the linked directory used by the rejection test.
            Files.walk(root.toPath()).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
    }

    private fun documentRoot(context: Context) = File(context.cacheDir, "chat-attachments").apply { mkdirs() }
    private fun mediaRoot(context: Context) = File(context.filesDir, "agent-files/chat-media").apply { mkdirs() }
    private fun importName(name: String) = "chat-att-${UUID.randomUUID()}-$name"

    private fun assertNoTemporaryAttachments(context: Context) {
        assertTrue(context.cacheDir.listFiles().orEmpty().none {
            it.name.startsWith("chat-vision-") || it.name.startsWith("chat-analysis-")
        })
    }

    private fun writeOrientedPhoto(file: File) {
        val bitmap = Bitmap.createBitmap(2400, 1200, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.RED)
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        } finally {
            bitmap.recycle()
        }
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
    }

    private fun writeModel(file: File) {
        val buffer = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        fun text(value: String) {
            val bytes = value.toByteArray()
            buffer.putLong(bytes.size.toLong()).put(bytes)
        }
        buffer.put("GGUF".toByteArray()).putInt(3).putLong(1L).putLong(1L)
        text("general.architecture")
        buffer.putInt(8)
        text("qwen35")
        text("fixture.weight")
        buffer.putInt(1).putLong(1L).putInt(0).putLong(0L)
        while (buffer.position() % 32 != 0) buffer.put(0.toByte())
        buffer.putFloat(0f)
        file.writeBytes(buffer.array().copyOf(buffer.position()))
    }
}
