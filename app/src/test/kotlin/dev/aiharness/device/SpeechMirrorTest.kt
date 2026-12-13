package dev.aiharness.device

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Avoid opening bundled models even when exercising the legacy download code. */
internal fun syntheticSpeechContext(context: Context, filesDir: File) = object : ContextWrapper(context) {
    override fun getFilesDir(): File = filesDir
    override fun getAssets(): AssetManager = throw IOException("No bundled models in this fixture")
}

/** Socket-free transport; request properties are set by the real downloader. */
internal open class SpeechDownloadResponse(
    url: URL,
    private val body: InputStream,
    private val status: Int = 200,
    private val contentRange: String? = null,
) : HttpURLConnection(url) {
    constructor(url: URL, bytes: ByteArray, status: Int = 200, contentRange: String? = null) :
        this(url, ByteArrayInputStream(bytes), status, contentRange)

    override fun connect() = error("No sockets in this fixture")
    override fun usingProxy() = false
    override fun disconnect() = Unit
    override fun getResponseCode() = status
    override fun getHeaderField(name: String): String? = if (name == "Content-Range") contentRange else null
    override fun getInputStream() = body
}

internal fun speechFixtureHash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpeechMirrorTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private fun assets() = SpeechAssets(syntheticSpeechContext(context, temp.root))
    @Before fun load() { loadBundledDownloadManifest(context) }

    @Test fun availablePrimariesAlwaysPrecedeBackups() {
        val bothHubs = listOf(DownloadMirror.MODELSCOPE, DownloadMirror.HUGGINGFACE_MIRROR, DownloadMirror.HUGGINGFACE)
        for (asset in SpeechAssets.asr + SpeechAssets.speakers.take(1)) {
            assertEquals(bothHubs, asset.sources.map { it.mirror })
            assertTrue(asset.sources.first().url.startsWith("https://modelscope.cn/"))
        }
        assertEquals(bothHubs.drop(1), SpeechAssets.speakers.single { it.path == "speakers/embedding.onnx" }.sources.map { it.mirror })
        assertEquals(bothHubs.drop(1) + DownloadMirror.SELF_HOSTED, SpeechAssets.customVoiceTts.first().sources.map { it.mirror })
    }
    private fun asset(bytes:ByteArray):SpeechAsset = SpeechAsset(
        "test-mirrors/${UUID.randomUUID()}.onnx", bytes.size.toLong(), speechFixtureHash(bytes),
        listOf(
            MirrorSource(DownloadMirror.HUGGINGFACE, "https://huggingface.co/owner/repo/resolve/main/model.onnx"),
            MirrorSource(DownloadMirror.MODELSCOPE, "https://modelscope.cn/primary"),
        ),
    )
    @Test fun primaryFailureFallsBackAndCompletesVerifiedFile()=runBlocking{
        val bytes="verified-onnx-fixture".toByteArray();val calls=mutableListOf<String>()
        val assets=assets();val a=asset(bytes)
        assets.downloadAsset(a) { url ->
            calls += url.host
            if (url.host == "modelscope.cn") SpeechDownloadResponse(url, byteArrayOf(), 503)
            else SpeechDownloadResponse(url, bytes)
        }
        assertEquals(listOf("modelscope.cn", "hf-mirror.com"), calls)
        assertArrayEquals(bytes,assets.file(a.path).readBytes())
        assertEquals(a.sha256,assets.file(a.path+".verified").readText())
    }
    @Test fun vivianTriesPinnedPublisherHttpsBeforeExplicitHttp()=runBlocking {
        val assets = assets()
        val vivian = SpeechAssets.customVoiceTts.first()
        val calls = mutableListOf<String>()
        val error = kotlin.test.assertFailsWith<IllegalStateException> {
            assets.downloadAsset(vivian) { url ->
                calls += url.toExternalForm()
                throw IOException("fixture ${url.protocol} failure")
            }
        }
        assertEquals(vivian.sources.map { it.url } + vivian.sources.last().httpFallback, calls)
        assertTrue(error.message.orEmpty().contains("自建托底（HTTP · download.jimesarrice.cn）"))
        assertFalse(assets.file(vivian.path).exists())
        assertFalse(assets.file(vivian.path + ".verified").exists())
    }

    @Test fun corruptPrimaryIsNotAcceptedOrAppendedToBackup()=runBlocking{
        val bytes="good".toByteArray();val ranges=mutableListOf<String?>()
        val assets=assets();val a=asset(bytes)
        assets.downloadAsset(a) { url ->
            object : SpeechDownloadResponse(url, if (url.path == "/primary") "bad!".toByteArray() else bytes) {
                override fun getInputStream(): InputStream {
                    ranges += getRequestProperty("Range")
                    return super.getInputStream()
                }
            }
        }
        assertArrayEquals(bytes,assets.file(a.path).readBytes())
        assertEquals(listOf(null,null),ranges)
    }
}
