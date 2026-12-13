package dev.aiharness.device.video

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.BuildConfig
import dev.aiharness.core.engine.SpeechSynthesisService
import dev.aiharness.device.ApkProjectWorkspace
import dev.aiharness.device.CapabilityBroker
import dev.aiharness.device.ProjectStorageEnvironment
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],shadows=[ProjectStorageEnvironment::class])
class VideoNarrationTest{
    private class Speech:SpeechSynthesisService{
        val calls=AtomicInteger()
        override suspend fun isAvailable()=true
        override suspend fun synthesize(text:String,voice:String?):ByteArray{
            if(calls.incrementAndGet()==1)throw IOException("Simulated connection lost after provider accepted request")
            val samples=4800
            return ByteBuffer.allocate(44+samples*2).order(ByteOrder.LITTLE_ENDIAN).apply{
                put("RIFF".toByteArray());putInt(36+samples*2);put("WAVEfmt ".toByteArray());putInt(16)
                putShort(1);putShort(1);putInt(48000);putInt(96000);putShort(2);putShort(16);put("data".toByteArray());putInt(samples*2)
                repeat(samples){putShort((it%200*20).toShort())}
            }.array()
        }
    }
    private suspend fun await(studio:VideoStudio,job:VideoJob):VideoJob=withTimeout(15000){
        while(studio.status(job.id)?.status=="RUNNING")delay(10)
        studio.status(job.id)!!
    }
    @Test fun unknownProviderSubmissionCannotBeRepeatedUntilUserExplicitlyRetries()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val app=ApplicationProvider.getApplicationContext<Application>();ProjectStorageEnvironment.permitted=true
        app.getSharedPreferences("apk-project-workspace",0).edit().clear().commit()
        app.getSharedPreferences("video-studio-confirmations",0).edit().clear().commit()
        val store=VideoProjectStore(app,ApkProjectWorkspace(app,CapabilityBroker(app)))
        val p=store.create("合成未知回执验收","无外部网络与计费调用")
        val draft=store.script(p.id,listOf("确认之后才可以合成。"))
        val speech=Speech();val studio=VideoStudio(app,store,speech,VideoWebRenderer(app))
        assertFailsWith<IllegalStateException>{studio.narrate(p.id)};assertEquals(0,speech.calls.get())
        store.confirmFromUi(p.id,draft.revision,draft.scriptDigest)
        assertEquals("FAILED",await(studio,studio.narrate(p.id)).status);assertEquals(1,speech.calls.get())
        val rejected=await(studio,studio.narrate(p.id))
        assertEquals("FAILED",rejected.status);assertTrue(rejected.message.contains("未知"));assertEquals(1,speech.calls.get())
        studio.retryFromUi(p.id,"s1")
        val retried=studio.job.value!!
        assertEquals("SUCCEEDED",await(studio,retried).status);assertEquals(2,speech.calls.get())
        val ready=store.get(p.id);assertTrue(ready.sentences.single().audio.isNotBlank())
        assertEquals("SUCCEEDED",await(studio,studio.narrate(p.id)).status);assertEquals(2,speech.calls.get())
        store.use(p.id){check(file(project().sentences.single().audio).delete())}
        assertEquals("SUCCEEDED",await(studio,studio.narrate(p.id)).status);assertEquals(2,speech.calls.get())
        assertTrue(store.use(p.id){file(project().sentences.single().audio).isFile})
        Unit
    }
}
