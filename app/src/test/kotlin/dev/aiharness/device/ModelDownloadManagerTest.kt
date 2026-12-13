package dev.aiharness.device

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.net.ServerSocket
import kotlin.concurrent.thread
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ModelDownloadManagerTest {
    @Test fun resumesAcrossPublicSourcesAndVerifiesBeforePublishing() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        loadBundledDownloadManifest(context)
        val store = LocalModelStore(context)
        val manager = ModelDownloadManager(store)
        val content = byteArrayOf(1, 2, 3, 4)
        val fileName = "download-fallback-${System.nanoTime()}.gguf"
        val model = DownloadableModel("test-fallback", "test", fileName, content.size.toLong(), speechFixtureHash(content), 0,
            sources = listOf(
                MirrorSource(DownloadMirror.SELF_HOSTED, "https://models.example/model.gguf"),
                MirrorSource(DownloadMirror.HUGGINGFACE, "https://huggingface.co/owner/model/resolve/main/model.gguf"),
                MirrorSource(DownloadMirror.MODELSCOPE, "https://modelscope.cn/models/owner/model/resolve/master/model.gguf"),
            ))
        val part = File(store.modelsDir, StorageBudget.partialName(fileName)).apply { writeBytes(content.copyOf(2)) }
        val finalFile = File(store.modelsDir, fileName)
        val hosts = mutableListOf<String>()
        val headers = mutableListOf<Triple<String?, String?, String?>>()
        try {
            manager.start(model) { url ->
                hosts += url.host
                val official = url.host == "huggingface.co"
                object : SpeechDownloadResponse(url, content.copyOfRange(2, 4), if (official) 206 else 404, "bytes 2-3/4") {
                    override fun getResponseCode(): Int {
                        headers += Triple(getRequestProperty("Range"), getRequestProperty("Authorization"), getRequestProperty("Cookie"))
                        return super.getResponseCode()
                    }
                }
            }
            val result = withTimeout(10_000) {
                manager.state.first { it.status == DownloadStatus.COMPLETED || it.status == DownloadStatus.FAILED }
            }
            assertEquals(result.message, DownloadStatus.COMPLETED, result.status)
            assertEquals(DownloadMirror.HUGGINGFACE, result.mirror)
            assertEquals(listOf("modelscope.cn", "hf-mirror.com", "huggingface.co"), hosts)
            assertTrue(headers.isNotEmpty() && headers.all { it == Triple("bytes=2-", null, null) })
            assertArrayEquals(content, finalFile.readBytes())
            assertFalse(part.exists())
        } finally {
            manager.cancel()
            part.delete()
            finalFile.delete()
        }
    }

    @Test fun cancelledReadFinishesBeforeReplacementWritesSameFile() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = LocalModelStore(context)
        val manager = ModelDownloadManager(store)
        val headersSent = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val server = ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"))
        val content = byteArrayOf(1, 2, 3, 4)
        val worker = thread(isDaemon = true, name = "download-test-server") {
            runCatching {
                repeat(2) {
                    server.accept().use { socket ->
                        socket.soTimeout = 10_000
                        val reader = socket.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) { }
                        val output = socket.getOutputStream()
                        output.write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\n".toByteArray())
                        output.flush()
                        headersSent.countDown()
                        releaseRead.await(10, TimeUnit.SECONDS)
                        output.write(content)
                        output.flush()
                    }
                }
            }
        }
        val fileName = "download-race-${System.nanoTime()}.gguf"
        val model = DownloadableModel("test", "test", fileName, 4, "", 0,
            sources = listOf(MirrorSource(DownloadMirror.MODELSCOPE,
                "https://modelscope.cn/model")))
        val fixture = java.net.URL("http://127.0.0.1:${server.localPort}/model")
        val connect: (java.net.URL) -> java.net.HttpURLConnection = { fixture.openConnection() as java.net.HttpURLConnection }
        try {
            manager.start(model, connect)
            assertTrue(headersSent.await(10, TimeUnit.SECONDS))
            manager.cancel()
            assertFalse("cancelled task still owns partial file", manager.clearPartial(fileName))
            // Restart the same download while the previous task is blocked in a read.
            manager.start(model, connect)
            releaseRead.countDown()
            val result = withTimeout(15_000) {
                manager.state.first { it.status == DownloadStatus.COMPLETED || it.status == DownloadStatus.FAILED }
            }
            assertEquals(result.message, DownloadStatus.COMPLETED, result.status)
            assertArrayEquals(content, java.io.File(store.modelsDir, fileName).readBytes())
        } finally {
            releaseRead.countDown()
            manager.cancel()
            server.close()
            worker.join(1000)
        }
    }
}
