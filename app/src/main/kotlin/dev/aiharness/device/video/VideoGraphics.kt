package dev.aiharness.device.video

import android.graphics.Bitmap
import android.graphics.Canvas
import com.caverock.androidsvg.SVG
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Singleton
class VideoGraphics @Inject constructor(private val store:VideoProjectStore){
    suspend fun render(project:String,svgFrames:List<String>,format:String="png",width:Int=1024,height:Int=1024,delayMs:Int=100):List<File> = store.use(project){
        require(format in setOf("png","gif") && width in 1..2048 && height in 1..2048)
        require(svgFrames.isNotEmpty() && svgFrames.size<=120 && svgFrames.all{it.length<=1_000_000 && it.contains("<svg")})
        require(format=="gif" || svgFrames.size==1){"PNG一次渲染一个SVG"}
        require(format!="gif" || (width<=1024 && height<=1024 && width.toLong()*height*svgFrames.size<=80_000_000))
        require(delayMs in 10..60000)
        svgFrames.forEach{require(!it.contains("<!DOCTYPE",true) && !it.contains("<!ENTITY",true)){"SVG不支持外部实体"}
            require(!Regex("<(?:[A-Za-z0-9_]+:)?(?:animate|animateTransform|animateMotion|set)\\b",RegexOption.IGNORE_CASE).containsMatchIn(it)){"动画请提供按时间采样的静态 SVG 帧列表；不静默忽略 SMIL 动画"}}
        val output=fresh("graphics",format)
        var ok=false
        try{
            if(format=="png"){
                write("graphics/${output.nameWithoutExtension}-source.svg",svgFrames.single().toByteArray())
                val bitmap=svg(svgFrames.single(),width,height)
                try{output.outputStream().use{check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}}finally{bitmap.recycle()}
            }else output.outputStream().use{stream->
                GifFrames(stream,width,height,delayMs).use{gif->
                    svgFrames.forEachIndexed{i,source->currentCoroutineContext().ensureActive();write("graphics/${output.nameWithoutExtension}-source-$i.svg",source.toByteArray());val bitmap=svg(source,width,height);try{gif.frame(bitmap)}finally{bitmap.recycle()}}
                }
            }
            ok=true;listOf(output)
        }finally{if(!ok)output.delete()}
    }
    internal fun svg(source:String,width:Int,height:Int):Bitmap{
        val document=SVG.getFromString(source)
        document.setDocumentWidth(width.toFloat());document.setDocumentHeight(height.toFloat())
        return Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).also{document.renderToCanvas(Canvas(it))}
    }
}

/** Small streaming GIF89a writer. Fixed palette and bounded 9-bit LZW literal blocks. */
internal class GifFrames(private val stream:OutputStream,private val width:Int,private val height:Int,private val delayMs:Int):AutoCloseable{
    private fun byte(v:Int)=stream.write(v and 255)
    private fun short(v:Int){byte(v);byte(v ushr 8)}
    init{
        stream.write("GIF89a".toByteArray());short(width);short(height);byte(0xf7);byte(255);byte(0)
        for(i in 0..255){if(i<216){byte(i/36*51);byte(i/6%6*51);byte(i%6*51)}else{val gray=(i-216)*255/39;byte(gray);byte(gray);byte(gray)}}
        byte(0x21);byte(0xff);byte(11);stream.write("NETSCAPE2.0".toByteArray());byte(3);byte(1);short(0);byte(0)
    }
    fun frame(bitmap:Bitmap){
        require(bitmap.width==width && bitmap.height==height)
        byte(0x21);byte(0xf9);byte(4);byte(9);short((delayMs+5)/10);byte(255);byte(0)
        byte(0x2c);short(0);short(0);short(width);short(height);byte(0);byte(8)
        val encoded=ByteArrayOutputStream();var accumulator=0;var bits=0
        fun code(value:Int){accumulator=accumulator or (value shl bits);bits+=9;while(bits>=8){encoded.write(accumulator and 255);accumulator=accumulator ushr 8;bits-=8}}
        val row=IntArray(width);var literals=0;code(256)
        for(y in 0 until height){bitmap.getPixels(row,0,width,0,y,width,1)
            for(pixel in row){if(literals==200){code(256);literals=0}
                val index=if(pixel ushr 24<128)255 else (((pixel ushr 16 and 255)+25)/51).coerceIn(0,5)*36+(((pixel ushr 8 and 255)+25)/51).coerceIn(0,5)*6+(((pixel and 255)+25)/51).coerceIn(0,5)
                code(index);literals++
            }
        }
        code(257);if(bits>0)encoded.write(accumulator and 255)
        val data=encoded.toByteArray();var at=0
        while(at<data.size){val count=minOf(255,data.size-at);byte(count);stream.write(data,at,count);at+=count};byte(0)
    }
    override fun close(){byte(0x3b);stream.flush()}
}
