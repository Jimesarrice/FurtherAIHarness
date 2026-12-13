package dev.aiharness.device.video

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Base64
import android.webkit.*
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal data class RenderResult(val files:List<File>,val frameCount:Long,val capabilities:JsonObject)

/** A single project origin. Generated JavaScript receives only a bounded encoding bridge. */
@Singleton
class VideoWebRenderer @Inject constructor(@ApplicationContext private val context:Context){
    @SuppressLint("SetJavaScriptEnabled")
    internal suspend fun run(directory:File,project:VideoProject,frames:List<Int>?,audio:File?,output:File?,onProgress:(Int)->Unit={}):RenderResult{
        val sourceFile=checked(directory,"code/scene.js");require(sourceFile.length() in 20..1_000_000)
        val source=sourceFile.readBytes()
        checked(directory,"frames");checked(directory,"code/render-console.txt");checked(directory,"code/capabilities.json")
        val engine=context.assets.open("video-studio/engine.html").use{it.readBytes()}
        checked(directory,"code/engine.html").writeBytes(engine)
        val expected=project.format.frames(project.durationUs)
        require(project.durationUs>0 && project.durationUs<=1_800_000_000L)
        frames?.let{require(it.size in 1..24 && it.distinct().size==it.size && it.all{f->f>=0 && f<expected})}
        val completion=CompletableDeferred<RenderResult>()
        val bridge=Bridge(directory,project,frames,audio,output,completion,onProgress)
        var view:WebView?=null
        try{
            withContext(Dispatchers.Main.immediate){
                val web=WebView(context);view=web
                web.settings.apply{javaScriptEnabled=true;allowFileAccess=false;allowContentAccess=false;domStorageEnabled=false;javaScriptCanOpenWindowsAutomatically=false;setSupportMultipleWindows(false);mediaPlaybackRequiresUserGesture=true;mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW}
                web.layout(0,0,project.format.width,project.format.height)
                web.addJavascriptInterface(bridge,"VideoBridge")
                web.webChromeClient=object:WebChromeClient(){override fun onConsoleMessage(message:ConsoleMessage):Boolean{
                    val log=File(directory,"code/render-console.txt");if(log.length()<256*1024)log.appendText("${message.messageLevel()} ${message.message().take(4000)}\n");return true
                }}
                web.webViewClient=object:WebViewClient(){
                    override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest)=true
                    override fun shouldInterceptRequest(view:WebView,request:WebResourceRequest):WebResourceResponse{
                        val uri=request.url
                        fun response(type:String,data:ByteArray)=WebResourceResponse(type,"UTF-8",ByteArrayInputStream(data))
                        if(uri.scheme!="https" || uri.host!="video.aiharness.local")return response("text/plain",ByteArray(0))
                        return when(uri.path){
                            "/engine.html"->response("text/html",engine)
                            "/scene.js"->response("text/javascript",source)
                            else->{
                                val path=Uri.decode(uri.encodedPath.orEmpty().removePrefix("/project/"))
                                val file=runCatching{checked(directory,path)}.getOrNull()
                                if(!uri.path.orEmpty().startsWith("/project/") || file?.isFile!=true || file.length()>32L*1024*1024)response("text/plain",ByteArray(0))
                                else WebResourceResponse(when(file.extension.lowercase()){ "png"->"image/png";"jpg","jpeg"->"image/jpeg";"webp"->"image/webp";"svg"->"image/svg+xml";"gif"->"image/gif";"ttf"->"font/ttf";"woff2"->"font/woff2";else->"application/octet-stream"},null,file.inputStream())
                            }
                        }
                    }
                    override fun onPageFinished(view:WebView,url:String){
                        if(url!="https://video.aiharness.local/engine.html" || bridge.launched)return
                        bridge.launched=true
                        val config=buildJsonObject{put("mode",if(frames==null)"video" else "frames");put("width",project.format.width);put("height",project.format.height);put("fps",project.format.fps);put("durationUs",project.durationUs);put("frameCount",expected);put("bitrate",(project.format.width.toLong()*project.format.height*project.format.fps/10).coerceIn(2_000_000,40_000_000));put("segments",JsonArray(project.sentences.map{it.json()}));if(frames!=null)put("frames",JsonArray(frames.map(::JsonPrimitive)))}
                        view.evaluateJavascript("window.startVideoRun($config)",null)
                    }
                    override fun onReceivedError(view:WebView,request:WebResourceRequest,error:WebResourceError){if(request.isForMainFrame)completion.completeExceptionally(IllegalStateException("WebView加载失败：${error.description}"))}
                    override fun onRenderProcessGone(view:WebView,detail:RenderProcessGoneDetail):Boolean{completion.completeExceptionally(IllegalStateException("WebView渲染进程退出，工程已保留"));return true}
                }
                web.onResume();web.loadUrl("https://video.aiharness.local/engine.html")
            }
            val result=withTimeout(30*60*1000L){completion.await()}
            check(checked(directory,"code/scene.js").readBytes().contentEquals(source)){"画面代码在渲染期间发生变化，请重新渲染"}
            return result
        }finally{
            withContext(NonCancellable+Dispatchers.Main.immediate){view?.let{it.stopLoading();it.removeJavascriptInterface("VideoBridge");it.loadUrl("about:blank");it.destroy()}}
            bridge.close()
        }
    }
    private fun checked(root:File,relative:String):File{
        require(relative.isNotBlank() && !File(relative).isAbsolute && relative.split('/','\\').none{it==".." || it.isBlank()})
        var path=root
        relative.split('/','\\').forEach{part->path=File(path,part);require(!java.nio.file.Files.isSymbolicLink(path.toPath()))}
        require(path.canonicalPath.startsWith(root.canonicalPath+File.separator));return path
    }
    private class Bridge(val root:File,val project:VideoProject,val requested:List<Int>?,audio:File?,output:File?,val done:CompletableDeferred<RenderResult>,val progress:(Int)->Unit){
        @Volatile var launched=false
        private val files=mutableListOf<File>()
        private var count=0L
        private var capabilities=buildJsonObject{}
        private val writer=if(output!=null && audio!=null)AvcMp4Writer(output,audio,project.format,project.format.frames(project.durationUs))else null
        private var finished=false
        @Synchronized @JavascriptInterface fun packet(raw:String):String=try{
            check(!done.isCompleted){"渲染已经结束"};require(raw.length<=24*1024*1024)
            val p=Json.parseToJsonElement(raw).jsonObject
            when(p.text("type")){
                "capabilities"->{capabilities=p;File(root,"code/capabilities.json").writeText(p.toString())}
                "avcConfig"->{check(requested==null);writer!!.configure(Base64.decode(p.text("data"),Base64.DEFAULT))}
                "chunk"->{check(requested==null);writer!!.sample(Base64.decode(p.text("data"),Base64.DEFAULT),p.number("timestamp"),p.flag("key"));count++}
                "progress"->progress(p.number("frame").toInt())
                "png"->{
                    val frame=p.number("frame").toInt();check(requested!=null && files.size<requested.size && frame==requested[files.size])
                    val bytes=Base64.decode(p.text("data"),Base64.DEFAULT)
                    val options=BitmapFactory.Options().apply{inJustDecodeBounds=true};BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
                    require(options.outWidth==project.format.width && options.outHeight==project.format.height && options.outMimeType=="image/png")
                    val file=File(root,"frames/frame-$frame-${UUID.randomUUID().toString().take(8)}.png");file.writeBytes(bytes);files+=file;count++
                }
                "error"->error(p.text("message").take(8000))
                "done"->{
                    if(requested==null){check(count==project.format.frames(project.durationUs)){"实际编码帧数不符：$count"};val movie=writer!!.finish();Mp4AudioTrim.apply(movie,project.audioDelaySamples,project.durationUs);files+=movie}
                    else check(files.size==requested.size)
                    finished=true;done.complete(RenderResult(files.toList(),count,capabilities))
                }
                else->error("未知渲染消息")
            };"ok"
        }catch(error:Throwable){done.completeExceptionally(error);error.message?:"render failed"}
        @Synchronized fun close(){done.cancel();writer?.close();if(!finished)files.forEach{if(it.name.endsWith(".part"))it.delete()}}
    }
}

/** WebCodecs produces length-prefixed AVC; Android MediaMuxer receives Annex B samples. */
internal class AvcMp4Writer(private val output:File,audio:File,private val format:VideoFormat,private val expected:Long):AutoCloseable{
    private val muxer:MediaMuxer
    private val extractor=MediaExtractor()
    private var audioTrack=-1;private var videoTrack=-1;private var lengthSize=4;private var configuration:ByteArray?=null
    private var started=false;private var released=false;private var previous=-1L;private var frames=0L
    init{
        require(!output.exists());output.parentFile!!.mkdirs()
        muxer=MediaMuxer(output.path,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try{extractor.setDataSource(audio.path)
            val index=(0 until extractor.trackCount).first{extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)==MediaFormat.MIMETYPE_AUDIO_AAC}
            extractor.selectTrack(index);audioTrack=muxer.addTrack(extractor.getTrackFormat(index))
        }catch(e:Throwable){extractor.release();muxer.release();throw e}
    }
    fun configure(avcc:ByteArray){
        configuration?.let{check(it.contentEquals(avcc)){"编码器在成片中途改变格式"};return}
        require(avcc.size>=7 && avcc[0].toInt()==1);configuration=avcc.copyOf();lengthSize=(avcc[4].toInt() and 3)+1
        var pos=6
        fun parameter(count:Int):ByteArray{val out=ByteArrayOutputStream();repeat(count){require(pos+2<=avcc.size);val size=((avcc[pos].toInt() and 255) shl 8) or (avcc[pos+1].toInt() and 255);pos+=2;require(size>0 && pos+size<=avcc.size);out.write(byteArrayOf(0,0,0,1));out.write(avcc,pos,size);pos+=size};return out.toByteArray()}
        val sps=parameter(avcc[5].toInt() and 31);require(pos<avcc.size);val pps=parameter(avcc[pos++].toInt() and 255);require(sps.isNotEmpty() && pps.isNotEmpty())
        val media=MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,format.width,format.height).apply{setInteger(MediaFormat.KEY_FRAME_RATE,format.fps);setByteBuffer("csd-0",ByteBuffer.wrap(sps));setByteBuffer("csd-1",ByteBuffer.wrap(pps))}
        videoTrack=muxer.addTrack(media);muxer.start();started=true
    }
    fun sample(avc:ByteArray,timestamp:Long,key:Boolean){
        check(started && frames<expected && timestamp>previous)
        check(kotlin.math.abs(timestamp-frames*1_000_000/format.fps)<=1){"视频帧时间戳不连续"}
        if(frames==0L)check(key){"首帧必须为关键帧"}
        val annex=ByteArrayOutputStream(avc.size+32);var at=0
        while(at<avc.size){require(at+lengthSize<=avc.size);var length=0;repeat(lengthSize){length=(length shl 8) or (avc[at++].toInt() and 255)};require(length>0 && at+length<=avc.size);annex.write(byteArrayOf(0,0,0,1));annex.write(avc,at,length);at+=length}
        val bytes=annex.toByteArray();val info=MediaCodec.BufferInfo().apply{set(0,bytes.size,timestamp,if(key)MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)}
        muxer.writeSampleData(videoTrack,ByteBuffer.wrap(bytes),info);previous=timestamp;frames++
    }
    fun finish():File{
        check(started && frames==expected)
        val buffer=ByteBuffer.allocate(1024*1024);val info=MediaCodec.BufferInfo();var pts=-1L;var packets=0L
        while(true){buffer.clear();val size=extractor.readSampleData(buffer,0);if(size<0)break
            val time=packets*1024*1_000_000/48000;packets++
            check(time>pts)
            val sampleFlags=extractor.sampleFlags
            require(sampleFlags and (MediaExtractor.SAMPLE_FLAG_ENCRYPTED or MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME)==0){"不支持加密或未完整的AAC包"}
            val codecFlags=if(sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC!=0)MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            info.set(0,size,time,codecFlags);muxer.writeSampleData(audioTrack,buffer,info);pts=time;extractor.advance()
        }
        check(pts>=0);muxer.stop();started=false;close();return output
    }
    override fun close(){if(released)return;released=true;runCatching{if(started)muxer.stop()};muxer.release();extractor.release()}
}
