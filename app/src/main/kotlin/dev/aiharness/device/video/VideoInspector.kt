package dev.aiharness.device.video

import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

@Singleton
class VideoInspector @Inject constructor(private val store:VideoProjectStore){
    suspend fun inspect(project:String,timesMs:List<Long>?=null):JsonObject=store.use(project){
        val p=project();check(p.output.isNotBlank()){"尚无成功导出的成片"};val movie=file(p.output);require(movie.isFile)
        val tracks=mutableListOf<JsonObject>();val extractor=MediaExtractor()
        try{
            extractor.setDataSource(movie.path)
            for(index in 0 until extractor.trackCount){
                val format=extractor.getTrackFormat(index);val mime=format.getString(MediaFormat.KEY_MIME).orEmpty()
                tracks+=buildJsonObject{put("mime",mime);if(format.containsKey(MediaFormat.KEY_DURATION))put("durationUs",format.getLong(MediaFormat.KEY_DURATION))
                    if(mime.startsWith("video/")){
                        put("width",format.getInteger(MediaFormat.KEY_WIDTH));put("height",format.getInteger(MediaFormat.KEY_HEIGHT))
                        extractor.selectTrack(index);var count=0L;var last=-1L;var clock=true
                        while(extractor.sampleTime>=0){if(count%100==0L)currentCoroutineContext().ensureActive();val pts=extractor.sampleTime;check(pts>last){"视频时间戳不是递增序列"};if(kotlin.math.abs(pts-count*1_000_000/p.format.fps)>32)clock=false;last=pts;count++;if(!extractor.advance())break}
                        extractor.unselectTrack(index);put("frames",count);put("lastPtsUs",last);put("requestedFps",p.format.fps);put("frameClockMatches",clock);put("expectedFrames",p.format.frames(p.durationUs))
                    }
                }
            }
        }finally{extractor.release()}
        check(tracks.any{it.text("mime")==MediaFormat.MIMETYPE_VIDEO_AVC} && tracks.any{it.text("mime")==MediaFormat.MIMETYPE_AUDIO_AAC}){"成片缺少H264/AAC轨道"}
        val requested=timesMs?:listOf(0,p.durationUs/2000,(p.durationUs/1000-1000L/p.format.fps).coerceAtLeast(0)).distinct()
        require(requested.size<=12 && requested.all{it>=0 && it*1000<p.durationUs})
        val images=mutableListOf<JsonObject>();val retriever=MediaMetadataRetriever()
        var durationMs=0L
        try{
            retriever.setDataSource(movie.path);durationMs=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?:0
            for(time in requested){currentCoroutineContext().ensureActive();val bitmap=retriever.getFrameAtTime(time*1000,MediaMetadataRetriever.OPTION_CLOSEST)?:error("无法从成片抽帧")
                val png=fresh("frames","png");try{png.outputStream().use{check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}}finally{bitmap.recycle()}
                intermediate(png.relativeTo(directory).invariantSeparatorsPath)
                images+=buildJsonObject{put("requestedTimeMs",time);put("path",png.path)}
            }
        }finally{retriever.release()}
        buildJsonObject{put("path",movie.path);put("bytes",movie.length());put("durationMs",durationMs);put("narrationDurationUs",p.durationUs);put("aacPrimingSamplesTrimmed",p.audioDelaySamples);put("tracks",JsonArray(tracks));put("frames",JsonArray(images));put("next","使用view_image查看返回的真实成片帧，核对字幕、构图和内容；不把编码成功当作内容已经核查。")}.also{write("exports/verification.json",it.toString().toByteArray())}
    }
}
