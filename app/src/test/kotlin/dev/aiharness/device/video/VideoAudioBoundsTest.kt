package dev.aiharness.device.video

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class VideoAudioBoundsTest{
    @Test fun mergeWithoutRecipeKeepsLegacyPcmBytesAndSentenceTiming()=runBlocking{
        val directory=Files.createTempDirectory("video-audio-legacy-").toFile()
        try {
            fun wav(samples:ShortArray)=ByteBuffer.allocate(44+samples.size*2).order(ByteOrder.LITTLE_ENDIAN).apply{
                put("RIFF".toByteArray());putInt(36+samples.size*2);put("WAVEfmt ".toByteArray());putInt(16)
                putShort(1);putShort(1);putInt(48000);putInt(96000);putShort(2);putShort(16)
                put("data".toByteArray());putInt(samples.size*2);samples.forEach{putShort(it)}
            }.array()
            val first=shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE, -7)
            val second=shortArrayOf(23, -17)
            val a=File(directory,"first.wav").apply{writeBytes(wav(first))}
            val b=File(directory,"second.wav").apply{writeBytes(wav(second))}
            val dry=File(directory,"dry.wav")
            val spans=VideoAudio.merge(listOf(a,b),dry,gapMs=1)
            assertEquals(listOf(AudioSpan(0,62),AudioSpan(1062,1104)),spans)
            val mixed=VideoAudio.mix(dry,null,mapOf("s1" to spans[0].startUs,"s2" to spans[1].startUs)){
                error("Without a recipe no replacement track should be allocated")
            }
            assertEquals(dry,mixed.wav)
            assertTrue(mixed.effects.isEmpty())
            assertContentEquals(wav(first+ShortArray(48)+second),mixed.wav.readBytes())
        }finally{directory.deleteRecursively()}
        Unit
    }

    @Test fun fullTrackNormalizationCanUseItsOwnLimitAndFailureRemovesPartialOutput()=runBlocking{
        val directory=Files.createTempDirectory("video-audio-bounds-").toFile()
        try{
            val source=File(directory,"two-seconds.wav");val count=96000
            source.writeBytes(ByteBuffer.allocate(44+count*2).order(ByteOrder.LITTLE_ENDIAN).apply{
                put("RIFF".toByteArray());putInt(36+count*2);put("WAVEfmt ".toByteArray());putInt(16)
                putShort(1);putShort(1);putInt(48000);putInt(96000);putShort(2);putShort(16);put("data".toByteArray());putInt(count*2)
                repeat(count){putShort((it%100*50).toShort())}
            }.array())
            val limited=File(directory,"limited.wav")
            assertFailsWith<IllegalStateException>{VideoAudio.normalize(source,limited,maxSeconds=1)}
            assertFalse(limited.exists())
            val full=File(directory,"full.wav")
            assertEquals(96000L,VideoAudio.normalize(source,full,maxSeconds=1800).samples)
            assertFailsWith<IllegalArgumentException>{VideoAudio.normalize(source,File(directory,"invalid.wav"),maxSeconds=1801)}
        }finally{directory.deleteRecursively()}
        Unit
    }
}
