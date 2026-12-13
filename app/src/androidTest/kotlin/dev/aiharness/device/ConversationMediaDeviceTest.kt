package dev.aiharness.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import dev.aiharness.feature.workspace.SimpleDocxWriter
import dev.aiharness.feature.workspace.SimplePdfWriter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConversationMediaDeviceTest {
    @Test fun nativeTtsLoadsAndReportsMissingModelWithoutCrashing(){
        Qwen3TtsNative.ensureLoaded();Qwen3TtsNative.reset()
        try{
            Qwen3TtsNative.synthesize("/nonexistent-model-directory".toByteArray(),"你好".toByteArray(),2055,2)
            fail("Missing models must fail")
        }catch(expected:IllegalStateException){assertTrue(expected.message.orEmpty().contains("model",ignoreCase=true))}
    }

    @Test fun semanticMarkdownExportsHaveReadableChineseAndPaginatedTables(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        PDFBoxResourceLoader.init(context)
        val markdown=buildString{
            append("# Markdown 排版验收\n\n## 语义与中文\n\n**粗体重点**、*斜体说明*、[链接](https://example.com)。\n\n> 这是引用段落，保留中文。\n\n1. 第一个任务\n2. 第二个任务\n\n- [x] 已完成\n- [ ] 待办\n\n```kotlin\nval message = \"你好\"\n```\n\n## 跨页表格\n\n| 名称 | 数值 | 说明 |\n| --- | --- | --- |\n")
            repeat(100){append("| 项目${it+1} | ${it+1}.25 | 中文长文本用于检查表格换行与分页，内容不可丢失。 |\n")}
            append("\n## 结尾\n\nEND_OF_DOCUMENT 全文结束。\n")
        }
        val root=File(context.getExternalFilesDir(null),"v180-acceptance").apply{mkdirs()}
        File(root,"markdown-source.md").writeText(markdown)
        File(root,"markdown-layout.docx").writeBytes(SimpleDocxWriter.write(markdown))
        val pdf=SimplePdfWriter.write("Markdown 排版验收",markdown)
        assertEquals("%PDF-",pdf.take(5).toByteArray().toString(Charsets.US_ASCII))
        File(root,"markdown-layout.pdf").writeBytes(pdf)
        PDDocument.load(pdf).use{document->
            assertTrue("Long table must paginate",document.numberOfPages>=3)
            val text=PDFTextStripper().apply{sortByPosition=true}.getText(document)
            File(root,"markdown-extracted.txt").writeText(text)
            document.pages.first().resources.let{resources->resources.fontNames.forEach{name->
                val font=resources.getFont(name)
                val stream=font.cosObject.getDictionaryObject(com.tom_roush.pdfbox.cos.COSName.TO_UNICODE) as? com.tom_roush.pdfbox.cos.COSStream
                stream?.createInputStream()?.use{File(root,"font-${name.name}.cmap").writeBytes(it.readBytes())}
            }}
            android.graphics.pdf.PdfRenderer(android.os.ParcelFileDescriptor.open(File(root,"markdown-layout.pdf"),android.os.ParcelFileDescriptor.MODE_READ_ONLY)).use{renderer->
                repeat(renderer.pageCount){index->renderer.openPage(index).use{page->
                    val bitmap=android.graphics.Bitmap.createBitmap(page.width*2,page.height*2,android.graphics.Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(android.graphics.Color.WHITE)
                    page.render(bitmap,null,null,android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    File(root,"markdown-page-${index+1}.png").outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
                    bitmap.recycle()
                }}
            }
            assertTrue(text.contains("END_OF_DOCUMENT"))
            assertTrue(text.contains("100.25"))
            assertFalse(text.contains("**粗体重点**"))
        }
    }

    @Test fun optionalRealQwen3TtsProducesFiniteNonSilent24kAudio(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val privateDirectory=File(context.filesDir,"tts-device-test")
        val directory=if(File(privateDirectory,"qwen3-tts-0.6b-f16.gguf").canRead())privateDirectory else File(context.getExternalFilesDir(null),"tts-device-test")
        assumeTrue("Push on-demand acceptance models before running this test",File(directory,"qwen3-tts-0.6b-f16.gguf").exists())
        Qwen3TtsNative.ensureLoaded();Qwen3TtsNative.reset()
        val start=System.currentTimeMillis()
        val wav=Qwen3TtsNative.synthesize(directory.absolutePath.toByteArray(),"你好，这是端侧语音测试。".toByteArray(),2055,4)?:error("No synthesized audio")
        val synthesisMs=System.currentTimeMillis()-start
        val peakRss=File("/proc/self/status").readLines().firstOrNull{it.startsWith("VmHWM:")}.orEmpty()
        assertTrue(wav.size>4800)
        assertEquals("RIFF",wav.take(4).toByteArray().toString(Charsets.US_ASCII))
        val pcm=ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);assertEquals(24000,pcm.getInt(24))
        var max=0;var energy=0.0;var samples=0
        pcm.position(44)
        while(pcm.remaining()>=2){val sample=pcm.short.toInt();max=maxOf(max,abs(sample));energy+=sample.toDouble()*sample;samples++}
        assertTrue("Speech must not be silent",max>100 && energy/samples>100)
        val root=File(context.getExternalFilesDir(null),"v180-acceptance").apply{mkdirs()}
        val audio=File(root,"qwen3-tts-device.wav").apply{writeBytes(wav)}
        val completed=java.util.concurrent.CountDownLatch(1)
        val playbackError=java.util.concurrent.atomic.AtomicReference<String?>(null)
        val player=android.media.MediaPlayer()
        try{
            player.setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            player.setOnCompletionListener{completed.countDown()}
            player.setOnErrorListener{_,what,extra->playbackError.set("$what/$extra");completed.countDown();true}
            player.setDataSource(audio.absolutePath);player.prepare();player.start()
            assertTrue("Playback must complete",completed.await(15,java.util.concurrent.TimeUnit.SECONDS))
            assertNull(playbackError.get())
        }finally{player.release()}
        File(root,"qwen3-tts-metrics.txt").writeText("sampleRate=24000\nsamples=$samples\npeak=$max\nrms=${kotlin.math.sqrt(energy/samples)}\nelapsedMs=$synthesisMs\nprocessPeakRss=$peakRss\nandroidPlaybackCompleted=true\n")
    }
}
