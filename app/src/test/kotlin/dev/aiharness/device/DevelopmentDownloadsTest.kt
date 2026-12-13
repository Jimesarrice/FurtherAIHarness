package dev.aiharness.device

import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DevelopmentDownloadsTest {
    @Before fun load() { loadBundledDownloadManifest(ApplicationProvider.getApplicationContext()) }
    private fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
    private class Response(url:URL,val bytes:ByteArray,val status:Int=200,val location:String?=null,val declared:Long=bytes.size.toLong()):HttpURLConnection(url){
        override fun disconnect(){};override fun usingProxy()=false;override fun connect(){}
        override fun getResponseCode()=status;override fun getHeaderField(name:String)=if(name=="Location")location else null
        override fun getContentLengthLong()=declared;override fun getInputStream()=ByteArrayInputStream(bytes)
    }
    @Test fun primarySuccessDoesNotContactFallback()=runBlocking{
        val dir=Files.createTempDirectory("aih-primary-test-").toFile();val bytes="signed test".toByteArray();val calls=mutableListOf<String>();val spec=DevelopmentDownloads.Spec("termux","https://primary.example/a",hash(bytes),fallbackUrls=listOf("https://mirror.example/a"))
        DevelopmentDownloads.fetch(spec,dir,connect={calls+=it.host;Response(it,bytes)})
        assertEquals(listOf("primary.example"),calls);Unit
    }
    @Test fun unreachableOrHttpErrorPrimaryUsesVerifiedFallback()=runBlocking{
        for(networkFailure in listOf(true,false)){
            val dir=Files.createTempDirectory("aih-fallback-test-").toFile();val bytes="official payload".toByteArray();val calls=mutableListOf<String>();val messages=mutableListOf<String>();val spec=DevelopmentDownloads.Spec("termux","https://primary.example/a",hash(bytes),fallbackUrls=listOf("https://mirror.example/a"))
            val file=DevelopmentDownloads.fetch(spec,dir,progress={messages+=it},connect={calls+=it.host;if(it.host=="primary.example"){if(networkFailure)throw java.net.UnknownHostException("offline");Response(it,byteArrayOf(),503)}else Response(it,bytes)})
            assertEquals(listOf("primary.example","mirror.example"),calls);assertContentEquals(bytes,file.readBytes());assertTrue(messages.any{it.contains("自动切换")});assertTrue(dir.listFiles().orEmpty().none{it.extension=="part"})
        };Unit
    }
    @Test fun cancellationNeverStartsMirror()=runBlocking{
        val dir=Files.createTempDirectory("aih-cancel-test-").toFile();var calls=0;val spec=DevelopmentDownloads.Spec("termux","https://primary.example/a","0".repeat(64),fallbackUrls=listOf("https://mirror.example/a"))
        assertFailsWith<kotlinx.coroutines.CancellationException>{DevelopmentDownloads.fetch(spec,dir,connect={calls++;throw kotlinx.coroutines.CancellationException("user cancelled")})}
        assertEquals(1,calls);assertFalse(File(dir,"termux.apk").exists());Unit
    }
    @Test fun corruptedMirrorNeverPublishesAndAllErrorsAreAvailable()=runBlocking{
        val dir=Files.createTempDirectory("aih-bad-mirror-test-").toFile();var calls=0;val spec=DevelopmentDownloads.Spec("termux","https://primary.example/a","0".repeat(64),fallbackUrls=listOf("https://mirror.example/a"))
        val error=assertFailsWith<IllegalStateException>{DevelopmentDownloads.fetch(spec,dir,connect={calls++;if(calls==1)throw java.net.ConnectException("primary unreachable");Response(it,"corrupt".toByteArray())})}
        assertTrue(error.message!!.contains("SHA256_MISMATCH"));assertTrue(error.message!!.contains("primary unreachable"));assertEquals(2,calls);assertFalse(File(dir,"termux.apk").exists());assertTrue(dir.listFiles().orEmpty().isEmpty());Unit
    }
    @Test fun verifiedCacheDoesNotContactEitherSource()=runBlocking{
        val dir=Files.createTempDirectory("aih-cached-mirror-test-").toFile();val bytes="cached".toByteArray();File(dir,"termux.apk").writeBytes(bytes);val spec=DevelopmentDownloads.Spec("termux","https://primary.example/a",hash(bytes),fallbackUrls=listOf("https://mirror.example/a"))
        assertContentEquals(bytes,DevelopmentDownloads.fetch(spec,dir,connect={error("cache must avoid both sources")}).readBytes());Unit
    }
    @Test fun termuxTriesOfficialThenPublisherHttpsThenPinnedHttp()=runBlocking {
        val dir = Files.createTempDirectory("aih-termux-order-").toFile()
        val spec = DevelopmentDownloads.termux
        val pinnedMirror = DownloadManifests.requireLoaded().termux.sources.last()
        val calls = mutableListOf<String>()
        assertFailsWith<IllegalStateException> {
            DevelopmentDownloads.fetch(spec, dir, connect = { calls += it.toExternalForm(); Response(it, byteArrayOf(), 503) })
        }
        assertEquals(listOf(spec.url, pinnedMirror.url, pinnedMirror.httpFallback), calls)
        assertEquals(listOf(pinnedMirror.url), spec.fallbackUrls)
        calls.clear()
        assertFailsWith<IllegalStateException> {
            DevelopmentDownloads.fetch(spec.copy(expectedSha256 = "0".repeat(64)), dir,
                connect = { calls += it.toExternalForm(); Response(it, byteArrayOf(), 503) })
        }
        assertEquals(listOf(spec.url, pinnedMirror.url), calls)
        assertFalse(File(dir, "termux.apk").exists())
    }
    @Test fun publisherHttpExceptionIsPinnedAndFragmentIsRemoved() {
        val source = DownloadManifests.requireLoaded().toolchain.sources.single()
        val spec = DevelopmentDownloads.toolchain(source.httpFallback + "#")
        assertEquals(source.url, spec.url)
        assertEquals(DevelopmentDownloads.TOOLCHAIN_SHA256, spec.expectedSha256)
        assertFailsWith<IllegalArgumentException>{DevelopmentDownloads.toolchain("http://example.org/tools.apk")}
        assertFailsWith<IllegalArgumentException>{DevelopmentDownloads.toolchain("http://download.jimesarrice.cn/other")}
        assertFailsWith<IllegalArgumentException>{DevelopmentDownloads.toolchain("https://user:pass@example.org/tools.apk")}
    }
    @Test fun legacyToolchainDigestStillTriggersDedicatedBlock() {
        val current = DevelopmentDownloads.TOOLCHAIN_SHA256
        val legacy = DevelopmentDownloads.LEGACY_TOOLCHAIN_SHA256
        DevelopmentDownloads.verifyDigest(current.uppercase(), current)
        assertContains(assertFailsWith<IllegalArgumentException> {
            DevelopmentDownloads.verifyDigest(legacy.uppercase(), current)
        }.message.orEmpty(), "TOOLCHAIN_RELEASE_NOT_PUBLISHED")
        assertContains(assertFailsWith<IllegalArgumentException> {
            DevelopmentDownloads.verifyDigest(legacy, DevelopmentDownloads.TERMUX_SHA256)
        }.message.orEmpty(), "DOWNLOAD_SHA256_MISMATCH")
    }
    @Test fun validDownloadPublishesThenReusesOnlyVerifiedCache()=runBlocking {
        val dir=Files.createTempDirectory("aih-download-test-").toFile();val bytes="owned test APK payload".toByteArray();val spec=DevelopmentDownloads.Spec("termux","https://example.org/app.apk",hash(bytes));var requests=0;var identityChecks=0
        val file=DevelopmentDownloads.fetch(spec,dir,verify={identityChecks++},connect={requests++;Response(it,bytes)})
        assertContentEquals(bytes,file.readBytes());assertEquals(1,identityChecks)
        assertEquals(file,DevelopmentDownloads.fetch(spec,dir,verify={identityChecks++},connect={error("must use cache")}));assertEquals(2,identityChecks);assertEquals(1,requests);Unit
    }
    @Test fun mismatchedHashNeverReachesIdentityVerifierOrFinalApk()=runBlocking{
        val dir=Files.createTempDirectory("aih-corrupt-test-").toFile();var verified=false;val spec=DevelopmentDownloads.Spec("termux","https://example.org/app.apk","0".repeat(64))
        assertFailsWith<IllegalArgumentException>{DevelopmentDownloads.fetch(spec,dir,verify={verified=true},connect={Response(it,"HTML error".toByteArray())})}
        assertFalse(verified);assertFalse(File(dir,"termux.apk").exists());assertTrue(dir.listFiles().orEmpty().none{it.extension=="part"});Unit
    }
    @Test fun sizeAndTruncationAreRejectedBeforePublication()=runBlocking{
        val dir=Files.createTempDirectory("aih-size-test-").toFile();val bytes="1234".toByteArray()
        assertFailsWith<IllegalArgumentException>{DevelopmentDownloads.fetch(DevelopmentDownloads.Spec("termux","https://example.org/a",null,2),dir,connect={Response(it,bytes)})}
        assertFailsWith<IllegalArgumentException>{DevelopmentDownloads.fetch(DevelopmentDownloads.Spec("termux","https://example.org/a",null),dir,connect={Response(it,bytes,declared=8)})}
        assertFalse(File(dir,"termux.apk").exists());Unit
    }
    @Test fun redirectCannotDowngradeHttpsEvenOnPublisherHost()=runBlocking{
        val dir=Files.createTempDirectory("aih-redirect-test-").toFile()
        val source = DownloadManifests.requireLoaded().toolchain.sources.single()
        val spec = DevelopmentDownloads.toolchain(source.url)
        val calls = mutableListOf<String>()
        val error = assertFailsWith<IllegalStateException> {
            DevelopmentDownloads.fetch(spec, dir, connect = { url ->
                calls += url.toExternalForm()
                if (url.protocol == "https") Response(url, byteArrayOf(), 302, "http://download.jimesarrice.cn/redirect")
                else Response(url, "tampered".toByteArray())
            })
        }
        assertEquals(listOf(source.url, source.httpFallback), calls)
        assertContains(error.message.orEmpty(), "DOWNLOAD_HTTPS_DOWNGRADE_REJECTED")
        assertContains(error.message.orEmpty(), "DOWNLOAD_SHA256_MISMATCH")
        assertFalse(File(dir,"aih-toolchain.apk").exists())
    }
}
