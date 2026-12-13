package dev.aiharness.device

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Qwen4MobiDownloadTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun eligibilityUsesOnlyRamAndHasNoUpperLimit() {
        assertFalse(Qwen4MobiModel.hasRequiredRam(12L shl 30, 11L shl 30))
        assertFalse(Qwen4MobiModel.hasRequiredRam(0L, 12L shl 30))
        assertTrue(Qwen4MobiModel.hasRequiredRam(16_000_000_000L, 13L shl 30))
        assertTrue(Qwen4MobiModel.hasRequiredRam(0L, 14L shl 30))
        assertTrue(Qwen4MobiModel.hasRequiredRam(15L shl 30, 15L shl 30))
        for (gb in listOf(16L, 18L, 24L, 32L, 64L)) {
            assertTrue(Qwen4MobiModel.hasRequiredRam(gb shl 30, (gb - 1) shl 30))
            assertTrue(Qwen4MobiModel.hasRequiredRam(0L, (gb - 1) shl 30))
        }
    }

    @Test fun fixedManifestAndHttpsConfiguration() {
        val asset = listOf(File("src/main/assets/qwen4-mobi-model.txt"), File("app/src/main/assets/qwen4-mobi-model.txt"))
            .first { it.isFile }
        val parts = asset.reader().use(::readQwen4MobiParts)
        assertEquals(43, parts.size)
        assertEquals(23_892_555_970L, parts.sumOf { it.bytes })
        val manifest = asset.readText()
        val escape = manifest.replace("experts-htp-tiled/layer_000.bin", "models/../layer_000.bin")
        val duplicate = manifest.replace("experts-htp-tiled/layer_000.bin", "experts-htp-tiled/layer_001.bin")
        assertThrows(IllegalStateException::class.java) { readQwen4MobiParts(escape.reader()) }
        assertThrows(IllegalStateException::class.java) { readQwen4MobiParts(duplicate.reader()) }
        val defaults = Qwen4DownloadSources.DEFAULT.roots()
        assertEquals(1, defaults.size)
        assertEquals("www.modelscope.cn", defaults.single().host)
        assertTrue(defaults.single().encodedPath.endsWith("/resolve/16ea4129ca3ff78c72f378b7699ffecdd4f722ca/"))
        for (bad in listOf("http://mirror.test/model", "https://token@mirror.test/model", "https://mirror.test/?q=1", "https://mirror.test/#model")) {
            assertThrows(IllegalArgumentException::class.java) { Qwen4DownloadSources(modelScope = bad).roots() }
        }
        assertThrows(IllegalArgumentException::class.java) { Qwen4DownloadSources().roots() }
    }

    @Test fun incompleteDownloadResumesAndPublishesOnlyAfterAllPartsVerify() = runBlocking {
        val f = fixture()
        val calls = mutableListOf<Request>()
        var connected = true
        val downloader = f.downloader { chain ->
            val request = chain.request().also(calls::add)
            if (request.url.encodedPath.endsWith(f.expert.path)) {
                response(request, 200, f.expertBytes.toResponseBody())
            } else if (connected) {
                response(request, 200, interruptibleBody(f.denseBytes, 4) { throw IOException("fixture disconnect") })
            } else {
                assertEquals("bytes=4-", request.header("Range"))
                response(request, 206, f.denseBytes.copyOfRange(4, f.denseBytes.size).toResponseBody(), "bytes 4-9/10")
            }
        }
        assertThrows(IOException::class.java) { runBlocking { downloader.download(roots) {} } }
        assertFalse(f.model.root.exists())
        assertEquals(10L, downloader.partial()?.downloadedBytes)
        assertEquals(1, downloader.partial()?.completedFiles)
        assertEquals(6L, downloader.space().requiredFreeBytes)
        connected = false
        val progress = mutableListOf<Qwen4DownloadProgress>()
        downloader.download(roots) {
            progress += it
            if (it.currentFile != null) assertFalse(f.model.root.exists())
        }
        assertEquals(3, calls.size)
        assertEquals("/model/${f.dense.path}", calls.last().url.encodedPath)
        assertEquals(16L, progress.last().downloadedBytes)
        assertEquals(2, progress.last().completedFiles)
        assertTrue(f.model.ready())
        assertNull(downloader.partial())
        assertEquals(0L, downloader.space().requiredFreeBytes)
        downloader.download(roots) { assertEquals(2, it.completedFiles) }
        assertEquals(3, calls.size)
        f.model.dense.appendText("x")
        assertFalse(f.model.ready())
        assertTrue(f.model.delete(f.model.dense))
        assertFalse(f.model.root.exists())
    }

    @Test fun fallsBackInOrderAndRestartsAnInvalidPrefix() = runBlocking {
        val f = fixture()
        val partial = f.partial(f.expert)
        partial.writeText("bad")
        val attempts = mutableListOf<Pair<String, String?>>()
        val downloader = f.downloader { chain ->
            val request = chain.request()
            if (request.url.encodedPath.endsWith(f.dense.path)) {
                response(request, 200, f.denseBytes.toResponseBody())
            } else {
                val range = request.header("Range")
                attempts += request.url.host to range
                when (request.url.host) {
                    "modelscope.test" -> response(request, 404)
                    "hf-mirror.test" -> response(request, 206, byteArrayOf(1, 2).toResponseBody(), "bytes 4-5/6")
                    else -> if (range != null) {
                        response(request, 206, f.expertBytes.copyOfRange(3, 6).toResponseBody(), "bytes 3-5/6")
                    } else response(request, 200, f.expertBytes.toResponseBody())
                }
            }
        }
        val ordered = Qwen4DownloadSources(
            modelScope = "https://modelscope.test/model",
            hfMirror = "https://hf-mirror.test/model",
            huggingFace = "https://huggingface.test/model",
        ).roots()
        downloader.download(ordered) {}
        assertEquals(listOf(
            "modelscope.test" to "bytes=3-", "hf-mirror.test" to "bytes=3-",
            "huggingface.test" to "bytes=3-", "huggingface.test" to null,
        ), attempts)
        assertTrue(f.model.ready())
    }

    @Test fun rangeRejectedOrIgnoredIsReplacedFromZero() = runBlocking {
        for (status in listOf(200, 416)) {
            val f = fixture()
            f.partial(f.expert).writeText("bad")
            val ranges = mutableListOf<String?>()
            val downloader = f.downloader { chain ->
                val request = chain.request()
                if (request.url.encodedPath.endsWith(f.dense.path)) {
                    response(request, 200, f.denseBytes.toResponseBody())
                } else {
                    val range = request.header("Range").also(ranges::add)
                    if (range != null && status == 416) response(request, 416)
                    else response(request, 200, f.expertBytes.toResponseBody())
                }
            }
            downloader.download(roots) {}
            assertEquals(if (status == 416) listOf("bytes=3-", null) else listOf("bytes=3-"), ranges)
            assertTrue(f.model.ready())
        }
    }

    @Test fun cancellationCancelsCallAndPreservesBytesUntilExplicitDeletion() = runBlocking {
        val f = fixture()
        val reading = CompletableDeferred<Call>()
        val downloader = f.downloader { chain ->
            val call = chain.call()
            response(chain.request(), 200, interruptibleBody(f.expertBytes, 3) {
                reading.complete(call)
                val deadline = System.nanoTime() + 5_000_000_000L
                while (!call.isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
                throw IOException("fixture interrupted")
            })
        }
        val job = launch(Dispatchers.IO) { downloader.download(roots) {} }
        val call = withTimeout(5_000) { reading.await() }
        withTimeout(5_000) { job.cancelAndJoin() }
        assertTrue(call.isCanceled())
        assertEquals(3L, downloader.partial()?.downloadedBytes)
        assertFalse(f.model.root.exists())
        assertTrue(downloader.deletePartial())
        assertFalse(downloader.deletePartial())
        assertNull(downloader.partial())
    }

    @Test fun refusesInsufficientDiskSpaceBeforeNetwork() {
        val f = fixture()
        val insufficient = Qwen4MobiDownloader(f.model, Long.MAX_VALUE, noNetwork)
        assertThrows(IllegalStateException::class.java) { insufficient.preflight() }
    }

    @Test fun rejectsSymlinkPartAndClearsItWithoutTouchingTheTarget() {
        val f = fixture()
        val outside = temp.newFolder()
        val external = File(outside, "keep.bin").apply { writeText("untouched") }
        val partial = f.partial(f.expert)
        try {
            Files.createSymbolicLink(partial.toPath(), external.toPath())
        } catch (e: IOException) {
            assumeNoException(e)
        } catch (e: UnsupportedOperationException) {
            assumeNoException(e)
        }
        val downloader = Qwen4MobiDownloader(f.model, 0L, noNetwork)
        assertThrows(IllegalStateException::class.java) { downloader.preflight() }
        assertNotNull(downloader.partial())
        assertTrue(downloader.deletePartial())
        assertEquals("untouched", external.readText())
    }

    @Test fun refusesFilesOutsideTheManifestAtPublish() = runBlocking {
        val f = fixture()
        val extra = File(f.partial(f.expert).parentFile, "extra.bin").apply { writeText("extra") }
        val downloader = f.downloader { chain ->
            val request = chain.request()
            val bytes = if (request.url.encodedPath.endsWith(f.expert.path)) f.expertBytes else f.denseBytes
            response(request, 200, bytes.toResponseBody())
        }
        assertThrows(IllegalStateException::class.java) { runBlocking { downloader.download(roots) {} } }
        assertFalse(f.model.root.exists())
        assertTrue(extra.delete())
        Qwen4MobiDownloader(f.model, 0L, noNetwork).download(roots) {}
        assertTrue(f.model.ready())
    }

    @Test fun wrongDigestCannotPublishAndLocalImportStillUsesTheSameReceipt() = runBlocking {
        val f = fixture()
        val downloader = f.downloader { chain ->
            val request = chain.request()
            val bytes = if (request.url.encodedPath.endsWith(f.expert.path)) f.expertBytes else ByteArray(10)
            response(request, 200, bytes.toResponseBody())
        }
        assertThrows(IOException::class.java) { runBlocking { downloader.download(roots) {} } }
        assertFalse(f.model.root.exists())
        assertEquals(1, downloader.partial()?.completedFiles)
        assertNotNull(downloader.partial())
        f.model.install(mapOf(
            f.expert.path to Qwen4MobiModel.Source(f.expert.bytes) { f.expertBytes.inputStream() },
            f.dense.path to Qwen4MobiModel.Source(f.dense.bytes) { f.denseBytes.inputStream() },
        ), 0L) {}
        assertTrue(f.model.ready())
        assertTrue(downloader.deletePartial())
        assertTrue(f.model.ready())
    }

    private fun fixture() = Fixture(temp.newFolder())

    private class Fixture(private val storage: File) {
        val expertBytes = "expert".toByteArray()
        val denseBytes = "dense-data".toByteArray()
        val expert = part("experts-htp-tiled/layer_000.bin", expertBytes)
        val dense = part(Qwen4MobiModel.DENSE, denseBytes)
        val model = Qwen4MobiModel({ storage }) { listOf(expert, dense) }

        fun downloader(reply: (okhttp3.Interceptor.Chain) -> Response): Qwen4MobiDownloader =
            Qwen4MobiDownloader(model, 0L, OkHttpClient.Builder().addInterceptor(reply).build())

        fun partial(part: Qwen4MobiModel.Part) = File(storage, ".qwen4-mobi-download/${part.path}.part").also {
            it.parentFile?.mkdirs()
        }

        private fun part(path: String, data: ByteArray) = Qwen4MobiModel.Part(
            path, data.size.toLong(), MessageDigest.getInstance("SHA-256").digest(data).toHex(),
        )
    }

    private fun response(request: Request, status: Int, body: ResponseBody = ByteArray(0).toResponseBody(), range: String? = null) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture").body(body)
            .apply { if (range != null) header("Content-Range", range) }.build()

    private fun interruptibleBody(bytes: ByteArray, prefix: Int, afterPrefix: () -> Nothing): ResponseBody =
        object : ResponseBody() {
            private val input = object : Source {
                private val initial = Buffer().write(bytes, 0, prefix)
                override fun read(sink: Buffer, byteCount: Long): Long =
                    if (initial.size > 0L) initial.read(sink, byteCount) else afterPrefix()
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
            }.buffer()
            override fun contentType(): MediaType? = null
            override fun contentLength() = bytes.size.toLong()
            override fun source() = input
        }

    private companion object {
        val roots = Qwen4DownloadSources(modelScope = "https://modelscope.test/model").roots()
        val noNetwork = OkHttpClient.Builder().addInterceptor { error("unexpected network call") }.build()
    }
}
