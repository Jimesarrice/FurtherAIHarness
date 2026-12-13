package dev.aiharness.device.video

import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoPipelineDeviceTest{
    private fun root()=File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null),"v190-acceptance").apply{mkdirs()}
    private fun wave(file:File,rate:Int,samples:Int,tone:Double):File{
        val b=ByteBuffer.allocate(44+samples*2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray());b.putInt(36+samples*2);b.put("WAVEfmt ".toByteArray());b.putInt(16);b.putShort(1);b.putShort(1);b.putInt(rate);b.putInt(rate*2);b.putShort(2);b.putShort(16);b.put("data".toByteArray());b.putInt(samples*2)
        repeat(samples){b.putShort((kotlin.math.sin(it*tone*2*Math.PI/rate)*10000).toInt().toShort())};file.writeBytes(b.array());return file
    }
    @Test fun normalizesMergesAndRoundTripsAacWithSampleBasedTiming()=runBlocking{
        val dir=File(root(),"audio-${System.nanoTime()}").apply{mkdirs()}
        val a=wave(File(dir,"a24k.wav"),24000,24000,440.0)
        val b=wave(File(dir,"b48k.wav"),48000,48000,660.0)
        val x=File(dir,"a-normal.wav");val y=File(dir,"b-normal.wav")
        assertEquals(48000L,VideoAudio.normalize(a,x).samples);assertEquals(48000L,VideoAudio.normalize(b,y).samples)
        val joined=File(dir,"narration.wav");val spans=VideoAudio.merge(listOf(x,y),joined,100)
        assertEquals(listOf(AudioSpan(0,1000000),AudioSpan(1100000,2100000)),spans)
        assertEquals(100800L,VideoAudio.info(joined).samples)
        val encoded=File(dir,"narration.m4a");VideoAudio.encodeAac(joined,encoded)
        val decoded=VideoAudio.normalize(encoded,File(dir,"decoded.wav"))
        assertEquals(48000,decoded.sampleRate);assertTrue(kotlin.math.abs(decoded.samples-100800)<=4096)
        File(root(),"audio-metrics.txt").writeText("normalizedSampleRate=48000\nnormalizedChannels=1\nmergedSamples=100800\ndurationUs=2100000\nsecondSentenceStartUs=1100000\naacDecodedSamples=${decoded.samples}\n")
        Unit
    }
    @Suppress("DEPRECATION")
    @Test fun svgAndAnimatedGifRenderWithRealPlatformPixels(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val store=VideoProjectStore(context,dev.aiharness.device.ApkProjectWorkspace(context,dev.aiharness.device.CapabilityBroker(context)))
        val graphics=VideoGraphics(store)
        fun source(color:String)="""<svg xmlns="http://www.w3.org/2000/svg" width="64" height="36" viewBox="0 0 64 36"><rect width="64" height="36" fill="$color"/></svg>"""
        val red=graphics.svg(source("#ff0000"),64,36);val blue=graphics.svg(source("#0000ff"),64,36)
        try{
            assertEquals(android.graphics.Color.RED,red.getPixel(30,20));assertEquals(android.graphics.Color.BLUE,blue.getPixel(30,20))
            File(root(),"svg-preview.png").outputStream().use{red.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
            val gif=File(root(),"svg-animation.gif");gif.outputStream().use{out->GifFrames(out,64,36,100).use{it.frame(red);it.frame(blue)}}
            val bytes=gif.readBytes();val movie=android.graphics.Movie.decodeByteArray(bytes,0,bytes.size)?:error("GIF decode failed")
            assertEquals(64,movie.width());assertEquals(36,movie.height());assertEquals(200,movie.duration())
            val bitmap=android.graphics.Bitmap.createBitmap(64,36,android.graphics.Bitmap.Config.ARGB_8888)
            try{movie.setTime(0);movie.draw(android.graphics.Canvas(bitmap),0f,0f);assertEquals(android.graphics.Color.RED,bitmap.getPixel(30,20));movie.setTime(150);movie.draw(android.graphics.Canvas(bitmap),0f,0f);assertEquals(android.graphics.Color.BLUE,bitmap.getPixel(30,20))}finally{bitmap.recycle()}
            File(root(),"graphics-metrics.txt").writeText("svgPixels=true\ngifFrames=2\ngifDurationMs=200\ngifFramePixels=true\n")
        }finally{red.recycle();blue.recycle()}
    }
    @Test fun exportsCanvasAndWebgl1080p60WithRealH264AacAndInspectableFrames()=runBlocking{
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(root(),"render-${System.nanoTime()}").apply{mkdirs()};File(dir,"code").mkdirs();File(dir,"frames").mkdirs()
        val wave=wave(File(dir,"voice.wav"),48000,100800,440.0)
        val aac=File(dir,"voice.m4a");VideoAudio.encodeAac(wave,aac)
        val decodedVoice=File(dir,"aac-decoded.wav");VideoAudio.normalize(aac,decodedVoice)
        val delay=VideoAudio.encoderDelay(wave,decodedVoice);assertTrue(delay in 512..8192)
        File(dir,"code/scene.js").writeText("""
async function renderFrame(s){
 const gl=s.glCanvas.getContext('webgl',{preserveDrawingBuffer:true});
 if(!gl)throw Error('WebGL not available on device');
 gl.viewport(0,0,s.width,s.height);gl.clearColor(s.frame<60?0.9:0.1,0.12,s.frame<60?0.1:0.9,1);gl.clear(gl.COLOR_BUFFER_BIT);
 s.ctx.drawImage(s.glCanvas,0,0);s.ctx.fillStyle='#ffffff';s.ctx.font='bold 72px sans-serif';s.ctx.fillText('Canvas + WebGL 真机验收 / '+s.frame,100,200);
}
""".trimIndent())
        val p=VideoProject("video-0000000000000001","Acceptance","offline",dir.path,VideoFormat(),1,listOf(VideoSentence("s1","测试",startUs=0,endUs=2100000)),true,"READY",2100000,"",false,audioDelaySamples=delay)
        val renderer=VideoWebRenderer(context)
        val keys=renderer.run(dir,p,listOf(0,60,125),null,null)
        assertEquals(3,keys.files.size);assertTrue(keys.capabilities.flag("webCodecs"));assertTrue(keys.capabilities.flag("webgl"))
        for((i,image) in keys.files.withIndex()){
            val bitmap=BitmapFactory.decodeFile(image.path);assertEquals(1920,bitmap.width);assertEquals(1080,bitmap.height)
            val color=bitmap.getPixel(1800,900);if(i==0)assertTrue(android.graphics.Color.red(color)>android.graphics.Color.blue(color))else assertTrue(android.graphics.Color.blue(color)>android.graphics.Color.red(color));bitmap.recycle()
        }
        val output=File(dir,"final.mp4");val started=System.currentTimeMillis();val result=renderer.run(dir,p,null,aac,output)
        assertEquals(126L,result.frameCount);assertTrue(output.length()>10000)
        val extractor=MediaExtractor();var videoCount=0;var last=-1L;var audioFound=false
        try{
            extractor.setDataSource(output.path)
            assertEquals(2,extractor.trackCount)
            for(t in 0 until extractor.trackCount){val f=extractor.getTrackFormat(t);val mime=f.getString(MediaFormat.KEY_MIME)
                if(mime==MediaFormat.MIMETYPE_VIDEO_AVC){assertEquals(1920,f.getInteger(MediaFormat.KEY_WIDTH));assertEquals(1080,f.getInteger(MediaFormat.KEY_HEIGHT));extractor.selectTrack(t)
                    while(extractor.sampleTime>=0){assertTrue(extractor.sampleTime>last);last=extractor.sampleTime;videoCount++;if(!extractor.advance())break};extractor.unselectTrack(t)
                }else if(mime==MediaFormat.MIMETYPE_AUDIO_AAC)audioFound=true
            }
        }finally{extractor.release()}
        assertTrue(audioFound);assertEquals(126,videoCount);assertEquals(2083333L,last)
        val retriever=MediaMetadataRetriever()
        try{retriever.setDataSource(output.path);val movieMs=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong();assertTrue(kotlin.math.abs(movieMs-2100)<=17);val frame=retriever.getFrameAtTime(1500000,MediaMetadataRetriever.OPTION_CLOSEST)!!
            assertEquals(1920,frame.width);val color=frame.getPixel(1800,900);assertTrue(android.graphics.Color.blue(color)>android.graphics.Color.red(color));frame.recycle()
        }finally{retriever.release()}
        val finalDecoded=File(dir,"final-decoded.wav");val finalAudio=VideoAudio.normalize(output,finalDecoded)
        val finalDelay=VideoAudio.encoderDelay(wave,finalDecoded)
        assertEquals(0,finalDelay);assertTrue(kotlin.math.abs(finalAudio.samples-100800)<=1024)
        File(root(),"video-metrics.txt").writeText("width=1920\nheight=1080\nfps=60\nframes=$videoCount\nlastPtsUs=$last\naacPrimingSamples=$delay\nfinalDecodedSamples=${finalAudio.samples}\nfinalMeasuredDelaySamples=$finalDelay\naudioCodec=AAC\nvideoCodec=H264\nkeyframes=3\nwebglPixelChecks=true\nrenderElapsedMs=${System.currentTimeMillis()-started}\noutput=${output.path}\ncapabilities=${result.capabilities}\n")
        Unit
    }
}
