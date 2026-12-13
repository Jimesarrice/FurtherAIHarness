package dev.aiharness.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.engine.Qwen3TtsVoices
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Qwen3TtsVoicesDeviceTest {
    @Test fun selectedLocalVoicePersistsWithoutChangingOnlineVoice()=runBlocking{
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val store=SettingsStore.create(context)
        val before=store.settings.first()
        try{
            store.setQwenTtsVoice("serena")
            val restored=SettingsStore.create(context).settings.first()
            assertEquals("serena",restored.qwenTtsVoice)
            assertEquals(before.ttsVoice,restored.ttsVoice)
        }finally{store.setQwenTtsVoice(before.qwenTtsVoice)}
    }
    @Test fun twoSelectedPresetVoicesProduceRealDifferentNonSilentAudio(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val directory=File(context.filesDir,"tts-customvoice-test")
        assumeTrue("Install the on-demand CustomVoice acceptance bundle",File(directory,"qwen3-tts-0.6b-q8_0.gguf").isFile)
        val root=File(context.getExternalFilesDir(null),"v180-acceptance").apply{mkdirs()}
        val rows=mutableListOf<String>();val hashes=mutableSetOf<String>()
        for(id in listOf("vivian","uncle_fu")){
            val voice=Qwen3TtsVoices.resolve(id)
            Qwen3TtsNative.ensureLoaded();Qwen3TtsNative.reset()
            val start=System.currentTimeMillis()
            val audio=Qwen3TtsNative.synthesize(directory.absolutePath.toByteArray(),"你好，这是自选音色测试。".toByteArray(),2055,4,voice.speakerId)?:error("No audio for $id")
            val elapsed=System.currentTimeMillis()-start
            assertTrue(audio.size>4800)
            val pcm=ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(24000,pcm.getInt(24));pcm.position(44)
            var energy=0.0;var peak=0;var samples=0
            while(pcm.remaining()>=2){val sample=pcm.short.toInt();energy+=sample.toDouble()*sample;peak=maxOf(peak,kotlin.math.abs(sample));samples++}
            assertTrue("$id must produce non-silent speech",peak>100 && energy/samples>100)
            val hash=MessageDigest.getInstance("SHA-256").digest(audio).joinToString(""){"%02x".format(it)}
            hashes+=hash;File(root,"qwen3-voice-$id.wav").writeBytes(audio)
            rows+="voice=$id speakerId=${voice.speakerId} samples=$samples sampleRate=24000 rms=${kotlin.math.sqrt(energy/samples)} peak=$peak elapsedMs=$elapsed sha256=$hash"
        }
        assertEquals("Selected voices must produce distinct waveforms",2,hashes.size)
        File(root,"qwen3-voices-metrics.txt").writeText(rows.joinToString("\n")+"\n")
    }
}
