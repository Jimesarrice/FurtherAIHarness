package dev.aiharness.device.video

import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.engine.SpeechSynthesisService
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.*

 data class VideoJob(val id:String,val project:String,val operation:String,val status:String="RUNNING",val message:String="",val progress:Int=0,val files:List<String> = emptyList()){
    fun json()=buildJsonObject{put("id",id);put("project",project);put("operation",operation);put("status",status);put("message",message);put("progress",progress);put("files",JsonArray(files.map(::JsonPrimitive)))}
}

@Singleton
class VideoStudio @Inject constructor(@ApplicationContext private val context:Context,val store:VideoProjectStore,private val speech:SpeechSynthesisService,private val renderer:VideoWebRenderer){
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val gate=Mutex();private val history=ConcurrentHashMap<String,VideoJob>()
    private var active:Job?=null
    private val current=MutableStateFlow<VideoJob?>(null);val job=current.asStateFlow()
    val busy get()=current.value?.status=="RUNNING"
    init{scope.launch{runCatching{recoverInterrupted()}}}
    suspend fun recoverInterrupted(){
        if(busy)return
        for(p in store.list())store.use(p.id){
            val value=load()
            if(value.text("jobStatus")=="RUNNING" && history[value.text("jobId")]==null)
                patch("phase" to JsonPrimitive("INTERRUPTED"),"jobStatus" to JsonPrimitive("INTERRUPTED"),"lastError" to JsonPrimitive("上次任务在进程结束时中断，已有代码和音频保留；不会自动重提可能计费的合成。"))
        }
    }
    internal suspend fun <T> whileIdle(action:suspend()->T):T{
        check(gate.tryLock()){"已有视频或配音任务，请等待完成或取消后再操作"}
        return try{action()}finally{gate.unlock()}
    }
    fun status(id:String=""):VideoJob?=if(id.isBlank())current.value else history[id]
    fun cancel(){active?.cancel()}
    private fun update(value:VideoJob){history[value.id]=value;current.value=value}
    private suspend fun start(project:String,operation:String,action:suspend VideoProjectStore.Handle.(VideoJob)->List<File>):VideoJob{
        check(gate.tryLock()){"已有视频或配音任务运行，请等待完成或取消"}
        try{store.use(project){requireConfirmed()};VideoWorkService.begin(context,operation)}catch(e:Throwable){gate.unlock();throw e}
        val initial=VideoJob(UUID.randomUUID().toString(),project,operation);update(initial)
        active=scope.launch(OutboundPrivacy.active() ?: kotlin.coroutines.EmptyCoroutineContext){
            var terminal:VideoJob?=null
            try{
                val files=store.use(project){
                    requireConfirmed();patch("jobId" to JsonPrimitive(initial.id),"phase" to JsonPrimitive(operation),"jobStatus" to JsonPrimitive("RUNNING"),"lastError" to JsonPrimitive(""))
                    val files=action(initial)
                    patch("jobStatus" to JsonPrimitive("SUCCEEDED"));files
                }
                terminal=initial.copy(status="SUCCEEDED",message="完成",progress=100,files=files.map{it.path})
            }catch(e:CancellationException){
                withContext(NonCancellable){runCatching{store.use(project){patch("phase" to JsonPrimitive("INTERRUPTED"),"jobStatus" to JsonPrimitive("CANCELLED"))}}}
                terminal=(current.value?:initial).copy(status="CANCELLED",message="已取消；工程和已有音频保留")
            }catch(e:Throwable){
                runCatching{store.use(project){patch("phase" to JsonPrimitive("ERROR"),"jobStatus" to JsonPrimitive("FAILED"),"lastError" to JsonPrimitive(e.message.orEmpty().take(4000)))}}
                terminal=(current.value?:initial).copy(status="FAILED",message=e.message?:"处理失败")
            }finally{active=null;runCatching{VideoWorkService.end(context)};gate.unlock();update(terminal?:initial.copy(status="FAILED",message="任务异常退出"))}
        }
        return initial
    }
    private fun progress(initial:VideoJob,message:String,percent:Int){update(initial.copy(message=message,progress=percent.coerceIn(0,99)))}
    private data class RetrySpec(val revision:Int?,val digest:String?,val audio:String?,val state:String?)
    suspend fun narrate(project:String,sentence:String?=null):VideoJob=synthesize(project,sentence,null)
    private suspend fun synthesize(project:String,sentence:String?,retry:RetrySpec?):VideoJob{
        check(speech.isAvailable()){context.getString(dev.aiharness.core.ui.R.string.video_studio_tts_setup)}
        return start(project,"SYNTHESIZING"){initial->
            check(speech.isAvailable()){context.getString(dev.aiharness.core.ui.R.string.video_studio_tts_setup)}
            if(retry!=null){
                requireVersion(retry.revision,retry.digest)
                val rows=load().getValue("sentences").jsonArray.toMutableList();val index=rows.indexOfFirst{it.jsonObject.text("id")==sentence};require(index>=0)
                val row=rows[index].jsonObject
                if(retry.audio!=null)check(row.text("audio")==retry.audio && row.text("state")==retry.state){"句子配音状态已变化，请重新读取并确认"}
                rows[index]=JsonObject(row+mapOf("audio" to JsonPrimitive(""),"state" to JsonPrimitive("RETRY_CONFIRMED_BY_USER")));patch("sentences" to JsonArray(rows))
            }
            val p=project();val targets=p.sentences.indices.filter{sentence==null || p.sentences[it].id==sentence};require(targets.isNotEmpty()){"句子不存在"}
            val outputs=mutableListOf<File>()
            for((n,index) in targets.withIndex()){
                currentCoroutineContext().ensureActive();val values=load().getValue("sentences").jsonArray.toMutableList();val row=values[index].jsonObject
                if(row.text("audio").isNotBlank() && file(row.text("audio")).isFile)continue
                val cachedTake=row.text("take")
                if(retry==null && row.text("state")=="READY" && cachedTake.isNotBlank() && file(cachedTake).isFile){attach(index,file(cachedTake),row.text("source"));outputs+=file(cachedTake);continue}
                check(row.text("state")!="SYNTHESIS_UNKNOWN"){"第${index+1}句上次合成回执未知；请在对话中明确要求重试并使用video_narrate_retry，或在界面选择重试，避免重复云端计费"}
                progress(initial,"正在合成第${index+1}句 / ${p.sentences.size}",n*100/targets.size)
                values[index]=JsonObject(row+mapOf("state" to JsonPrimitive("SYNTHESIS_UNKNOWN")))
                patch("sentences" to JsonArray(values))
                val bytes=try { speech.synthesize(row.text("text")) } catch (denied: OutboundPrivacyDenied) {
                    values[index]=row
                    patch("sentences" to JsonArray(values))
                    throw denied
                }
                require(bytes.isNotEmpty() && bytes.size<=128*1024*1024)
                val extension=when{bytes.size>=4 && bytes.copyOfRange(0,4).contentEquals("RIFF".toByteArray())->"wav";bytes.size>=8 && bytes.copyOfRange(4,8).contentEquals("ftyp".toByteArray())->"m4a";else->"mp3"}
                val raw=fresh("audio/takes",extension).apply{writeBytes(bytes)}
                attach(index,raw,"tts");outputs+=raw
            }
            patch("phase" to JsonPrimitive(if(project().sentences.all{it.audio.isNotBlank()})"AUDIO_READY" else "AUDIO_PARTIAL"));outputs
        }
    }
    fun importStoppedRecording(project:String,sentence:String,take:File){
        scope.launch{
            try{importRecording(project,sentence,take)}catch(e:CancellationException){throw e}catch(e:Exception){
                runCatching{store.use(project){patch("lastError" to JsonPrimitive("录音原文件已保留：${take.path}。导入未完成：${e.message.orEmpty()}"),"pendingRecording" to JsonPrimitive(take.relativeTo(directory).invariantSeparatorsPath))}}
            }
        }
    }
    private suspend fun VideoProjectStore.Handle.attach(index:Int,take:File,source:String){
        val normalized=fresh("audio/segments","wav");val audio=VideoAudio.normalize(take,normalized)
        intermediate(normalized.relativeTo(directory).invariantSeparatorsPath)
        val rows=load().getValue("sentences").jsonArray.toMutableList();val row=rows[index].jsonObject
        rows[index]=JsonObject(row+mapOf("audio" to JsonPrimitive(normalized.relativeTo(directory).invariantSeparatorsPath),"source" to JsonPrimitive(source),"take" to JsonPrimitive(take.relativeTo(directory).invariantSeparatorsPath),"samples" to JsonPrimitive(audio.samples),"state" to JsonPrimitive("READY"),"startUs" to JsonPrimitive(0),"endUs" to JsonPrimitive(0)))
        patch("sentences" to JsonArray(rows),"durationUs" to JsonPrimitive(0),"audioTrack" to JsonPrimitive(""),"encodedTrack" to JsonPrimitive(""),"output" to JsonPrimitive(""),"cleanupPending" to JsonPrimitive(false))
    }
    suspend fun recordingTarget(project:String,sentence:String):File{
        check(!busy){"请先完成当前视频任务"}
        return store.use(project){requireConfirmed();require(project().sentences.any{it.id==sentence});fresh("audio/takes","m4a")}
    }
    suspend fun importRecording(project:String,sentence:String,take:File,revision:Int?=null,scriptDigest:String?=null)=start(project,"IMPORTING_RECORDING"){
        requireVersion(revision,scriptDigest)
        val index=project().sentences.indexOfFirst{it.id==sentence};require(index>=0)
        val expected=file(take.relativeTo(directory).invariantSeparatorsPath)
        require(expected.canonicalFile==take.canonicalFile && take.path.startsWith(file("audio/takes").path+File.separator) && take.length() in 1..128L*1024*1024)
        attach(index,take,"recording");patch("phase" to JsonPrimitive("AUDIO_PARTIAL"));listOf(take)
    }
    private fun VideoProjectStore.Handle.requireVersion(revision:Int?,scriptDigest:String?){
        if(revision!=null)check(project().revision==revision && digest()==scriptDigest){"文案已变化，请重新阅读确认；原始音频保留"}
    }
    suspend fun importProjectAudio(project:String,sentence:String,path:String,revision:Int,scriptDigest:String):VideoJob=start(project,"IMPORTING_AUDIO"){
        requireVersion(revision,scriptDigest);val index=project().sentences.indexOfFirst{it.id==sentence};require(index>=0)
        val source=file(path);require(source.isFile && source.length() in 1..128L*1024*1024){"音频必须为工程内1–128MiB的文件"}
        val raw=fresh("audio/takes",source.extension.takeIf{it.length in 1..8}?:"audio");source.copyTo(raw)
        attach(index,raw,"imported");patch("phase" to JsonPrimitive("AUDIO_PARTIAL"));listOf(raw)
    }
    suspend fun importUri(project:String,sentence:String,uri:android.net.Uri,revision:Int?=null,scriptDigest:String?=null):VideoJob=start(project,"IMPORTING_AUDIO"){
        requireVersion(revision,scriptDigest)
        val index=project().sentences.indexOfFirst{it.id==sentence};require(index>=0)
        val raw=fresh("audio/takes","audio")
        context.contentResolver.openInputStream(uri)?.use{input->raw.outputStream().use{out->val bytes=ByteArray(65536);var total=0L;while(true){currentCoroutineContext().ensureActive();val n=input.read(bytes);if(n<0)break;total+=n;require(total<=128L*1024*1024);out.write(bytes,0,n)}}}?:error("无法读取选中的音频")
        attach(index,raw,"imported");patch("phase" to JsonPrimitive("AUDIO_PARTIAL"));listOf(raw)
    }
    suspend fun retryFromUi(project:String,sentence:String,revision:Int?=null,scriptDigest:String?=null,audio:String?=null,state:String?=null):VideoJob =
        synthesize(project,sentence,RetrySpec(revision,scriptDigest,audio,state))
    private suspend fun VideoProjectStore.Handle.encodeTrack(wav:File):Pair<File,Int>{
        val aac=fresh("audio/encoded","m4a");intermediate(aac.relativeTo(directory).invariantSeparatorsPath);VideoAudio.encodeAac(wav,aac)
        val decoded=fresh("audio/encoded","wav");intermediate(decoded.relativeTo(directory).invariantSeparatorsPath);VideoAudio.normalize(aac,decoded,maxSeconds=1800)
        return aac to VideoAudio.encoderDelay(wav,decoded)
    }
    suspend fun merge(project:String)=start(project,"MERGING_AUDIO"){initial->
        val existing=load().getValue("sentences").jsonArray
        existing.forEachIndexed{i,v->val row=v.jsonObject;val audio=row.text("audio");if(audio.isBlank() || !file(audio).isFile){val take=row.text("take");check(take.isNotBlank() && file(take).isFile){"请先为每一句合成、录制或导入配音"};attach(i,file(take),row.text("source"))}}
        val p=project();check(p.sentences.isNotEmpty() && p.sentences.all{it.audio.isNotBlank() && file(it.audio).isFile}){"请先为每一句合成、录制或导入配音"}
        progress(initial,"合并配音与校验时间线",10)
        val recipeBytes=sfxBytes()
        val recipe=recipeBytes?.let{VideoSfx.parse(Json.parseToJsonElement(it.decodeToString()).jsonObject)}
        val narration=fresh("audio","wav");val spans=VideoAudio.merge(p.sentences.map{file(it.audio)},narration)
        val starts=p.sentences.mapIndexed{i,s->s.id to spans[i].startUs}.toMap()
        val mixed=VideoAudio.mix(narration,recipe,starts){fresh("audio","wav")}
        val duration=VideoAudio.info(mixed.wav).durationUs
        progress(initial,"编码 AAC 音轨",40)
        val (aac,delay)=encodeTrack(mixed.wav)
        val rows=load().getValue("sentences").jsonArray.mapIndexed{i,v->JsonObject(v.jsonObject+mapOf("startUs" to JsonPrimitive(spans[i].startUs),"endUs" to JsonPrimitive(spans[i].endUs)))}
        val audioPath=mixed.wav.relativeTo(directory).invariantSeparatorsPath
        val narrationPath=narration.relativeTo(directory).invariantSeparatorsPath
        val effects=buildJsonArray{
            for(effect in mixed.effects)add(buildJsonObject{
                put("sound",effect.sound);put("startUs",effect.start*1_000_000/VideoSfx.RATE)
                put("endUs",effect.end*1_000_000/VideoSfx.RATE);put("peak",effect.peak)
            })
        }
        write("script/timeline.json",buildJsonObject{
            put("format",p.format.json());put("durationUs",duration);put("audioTrack",audioPath);put("aacPrimingSamples",delay);put("sentences",JsonArray(rows))
            if(recipe!=null){put("narrationTrack",narrationPath);put("effects",effects)}
        }.toString().toByteArray())
        patch("sentences" to JsonArray(rows),"durationUs" to JsonPrimitive(duration),"narrationTrack" to JsonPrimitive(narrationPath),"audioTrack" to JsonPrimitive(audioPath),"encodedTrack" to JsonPrimitive(aac.relativeTo(directory).invariantSeparatorsPath),"audioDelaySamples" to JsonPrimitive(delay),"audioMixSfxDigest" to JsonPrimitive(recipeBytes?.let(::sha256).orEmpty()),"effects" to effects,"phase" to JsonPrimitive("TIMELINE_READY"))
        listOf(narration,mixed.wav,file("script/timeline.json")).distinct()
    }
    suspend fun frames(project:String,requested:List<Int>?=null)=start(project,"RENDERING_FRAMES"){initial->
        val p=project();check(p.durationUs>0){"请先合并音轨"};val count=p.format.frames(p.durationUs)
        val indexes=requested?:listOf(0,(count/2).toInt(),(count-1).toInt()).distinct()
        val result=renderer.run(directory,p,indexes,null,null){progress(initial,"渲染关键帧",it)}
        result.files.forEach{intermediate(it.relativeTo(directory).invariantSeparatorsPath)};patch("phase" to JsonPrimitive("KEYFRAMES_READY"));result.files
    }
    suspend fun export(project:String)=start(project,"RENDERING_VIDEO"){initial->
        requireFreshMix()
        check(project().durationUs>0 && load().text("audioTrack").isNotBlank()){"请先合并音轨"}
        val currentEncoded=load().text("encodedTrack")
        val encoded=if(currentEncoded.isNotBlank() && file(currentEncoded).isFile)file(currentEncoded)else{
            progress(initial,"重建已清理的编码音轨",0)
            val (aac,delay)=encodeTrack(file(load().text("audioTrack")))
            patch("encodedTrack" to JsonPrimitive(aac.relativeTo(directory).invariantSeparatorsPath),"audioDelaySamples" to JsonPrimitive(delay))
            aac
        }
        val p=project()
        val part=fresh("exports","mp4.part");intermediate(part.relativeTo(directory).invariantSeparatorsPath)
        val result=renderer.run(directory,p,null,encoded,part){frame->progress(initial,"编码 $frame / ${p.format.frames(p.durationUs)} 帧",(frame*100L/p.format.frames(p.durationUs)).toInt())}
        check(result.frameCount==p.format.frames(p.durationUs))
        // Project tools are locked during export, but an external editor can still change the recipe.
        requireFreshMix()
        val output=file(part.relativeTo(directory).invariantSeparatorsPath.removeSuffix(".part"))
        Files.move(part.toPath(),output.toPath(),StandardCopyOption.ATOMIC_MOVE)
        patch("output" to JsonPrimitive(output.relativeTo(directory).invariantSeparatorsPath),"phase" to JsonPrimitive("COMPLETE"),"cleanupPending" to JsonPrimitive(true))
        listOf(output)
    }
}

class VideoWorkService:Service(){
    override fun onTimeout(startId:Int,fgsType:Int){
        runCatching{dagger.hilt.android.EntryPointAccessors.fromApplication(applicationContext,VideoStudioEntryPoint::class.java).studio().cancel()}
        stopSelf()
    }
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        val manager=getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("video-studio","视频制作",NotificationManager.IMPORTANCE_LOW))
        val notification=Notification.Builder(this,"video-studio").setSmallIcon(android.R.drawable.ic_media_play).setContentTitle("Further AI Harness 视频制作").setContentText("正在处理视频工程，可返回应用查看进度").setOngoing(true).build()
        if(Build.VERSION.SDK_INT>=35)startForeground(1901,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
        else if(Build.VERSION.SDK_INT>=29)startForeground(1901,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1901,notification)
        return START_NOT_STICKY
    }
    companion object{
        fun begin(context:Context,operation:String){ContextCompat.startForegroundService(context,Intent(context,VideoWorkService::class.java).putExtra("operation",operation))}
        fun end(context:Context){context.stopService(Intent(context,VideoWorkService::class.java))}
    }
}
