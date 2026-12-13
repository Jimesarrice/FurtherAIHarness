package dev.aiharness.device.video

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.device.ApkProjectWorkspace
import dev.aiharness.device.ProjectTrash
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal fun JsonObject.text(key:String,default:String="")=this[key]?.jsonPrimitive?.contentOrNull?:default
internal fun JsonObject.number(key:String,default:Long=0)=this[key]?.jsonPrimitive?.longOrNull?:default
internal fun JsonObject.flag(key:String)=this[key]?.jsonPrimitive?.booleanOrNull==true
internal fun sha256(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}

data class VideoFormat(val width:Int=1920,val height:Int=1080,val fps:Int=60){
    init{require(width in 16..4096 && height in 16..4096 && width%2==0 && height%2==0 && fps in 1..120){"视频尺寸须为16–4096的偶数，帧率1–120"}}
    fun json()=buildJsonObject{put("width",width);put("height",height);put("fps",fps)}
    fun frames(durationUs:Long)=((durationUs*fps+999999)/1000000).coerceAtLeast(1)
}
data class VideoSentence(val id:String,val text:String,val audio:String="",val source:String="",val startUs:Long=0,val endUs:Long=0){
    fun json()=buildJsonObject{put("id",id);put("text",text);put("audio",audio);put("source",source);put("startUs",startUs);put("endUs",endUs)}
}
data class VideoProject(val id:String,val title:String,val request:String,val path:String,val format:VideoFormat,val revision:Int,
    val sentences:List<VideoSentence>,val confirmed:Boolean,val phase:String,val durationUs:Long,val output:String,val cleanupPending:Boolean,val audioDelaySamples:Int=0){
    val script:String get()=sentences.joinToString("\n"){it.text}
    val scriptDigest:String get()=sha256(JsonArray(sentences.map{JsonPrimitive(it.text)}).toString().toByteArray())
}

@Singleton
class VideoProjectStore @Inject constructor(@ApplicationContext private val context:Context,private val workspace:ApkProjectWorkspace){
    private val approvals=context.getSharedPreferences("video-studio-confirmations",0)
    internal suspend fun <T> use(id:String,block:suspend Handle.()->T):T=withContext(Dispatchers.IO){workspace.mutex.withLock{
        require(id.matches(Regex("video-[a-f0-9]{16}"))){"VIDEO_PROJECT_ID_INVALID"}
        val dir=workspace.project(id)
        require(dir.isDirectory && File(dir,"video-project.json").isFile){"视频工程不存在"}
        Handle(dir).block()
    }}
    internal inner class Handle(val directory:File){
        val id get()=directory.name
        fun file(relative:String):File{
            require(relative.isNotBlank() && !File(relative).isAbsolute && relative.split('/','\\').none{it==".." || it.isBlank()} && '\u0000' !in relative){"VIDEO_PATH_INVALID"}
            var next=directory
            relative.replace('\\','/').split('/').forEach{part->next=File(next,part);require(!Files.isSymbolicLink(next.toPath())){"VIDEO_SYMLINK_REJECTED"}}
            require(next.canonicalPath.startsWith(directory.canonicalPath+File.separator)){"VIDEO_PATH_ESCAPE"}
            return next
        }
        fun load():JsonObject=Json.parseToJsonElement(file("video-project.json").readText()).jsonObject
        fun save(value:JsonObject){
            val dest=file("video-project.json");val part=file("video-project.json.part")
            part.writeText(Json{prettyPrint=true}.encodeToString(JsonObject.serializer(),value))
            Files.move(part.toPath(),dest.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        }
        fun patch(vararg fields:Pair<String,JsonElement>){save(JsonObject(load()+fields))}
        fun write(relative:String,bytes:ByteArray):File=file(relative).apply{parentFile!!.mkdirs();outputStream().use{it.write(bytes)}}
        fun fresh(directory:String,extension:String)=file("$directory/${UUID.randomUUID()}.$extension").apply{parentFile!!.mkdirs()}
        fun digest(value:JsonObject=load())=sha256(JsonArray(value.getValue("sentences").jsonArray.map{JsonPrimitive(it.jsonObject.text("text"))}).toString().toByteArray())
        fun confirmationKey(value:JsonObject=load())="${value.number("revision")}:${digest(value)}"
        fun confirmed(value:JsonObject=load())=approvals.getString(id,null)==confirmationKey(value) && value.getValue("sentences").jsonArray.isNotEmpty()
        fun requireConfirmed(){check(confirmed()){"SCRIPT_CONFIRMATION_REQUIRED：请在对话中阅读文案并确认，调用video_script_confirm；也可在视频页面确认。修改文案后须重新确认"}}
        fun project():VideoProject{
            val v=load();val f=v.getValue("format").jsonObject
            v.getValue("sentences").jsonArray.forEach{row->for(key in listOf("audio","take")){val path=row.jsonObject.text(key);if(path.isNotBlank())file(path)}}
            for(key in listOf("output","audioTrack","narrationTrack")){val path=v.text(key);if(path.isNotBlank())file(path)}
            return VideoProject(id,v.text("title"),v.text("request"),directory.path,VideoFormat(f.number("width",1920).toInt(),f.number("height",1080).toInt(),f.number("fps",60).toInt()),v.number("revision",1).toInt(),
                v.getValue("sentences").jsonArray.map{it.jsonObject.let{s->VideoSentence(s.text("id"),s.text("text"),s.text("audio"),s.text("source"),s.number("startUs"),s.number("endUs"))}},confirmed(v),v.text("phase"),v.number("durationUs"),v.text("output"),v.flag("cleanupPending"),v.number("audioDelaySamples").toInt())
        }
        fun sfxBytes():ByteArray? {
            val source=file(VideoSfx.PATH)
            if(!source.exists())return null
            require(source.isFile){"音效配方不是文件"}
            return source.inputStream().use{input->
                // Bound reads even if the source was edited outside the app.
                val bytes=ByteArray(VideoSfx.MAX_RECIPE_BYTES+1)
                var count=0
                while(count<bytes.size){val n=input.read(bytes,count,bytes.size-count);if(n<0)break;count+=n}
                require(count<=VideoSfx.MAX_RECIPE_BYTES){"音效配方超过128KiB"}
                bytes.copyOf(count)
            }
        }
        fun requireFreshMix() {
            val expected=load().text("audioMixSfxDigest")
            val current=sfxBytes()?.let(::sha256).orEmpty()
            check(current==expected){"音效配方已变化，请先重新运行 video_audio_merge"}
        }

        fun intermediates():List<File>{
            val v=load();val keep=setOf(v.text("output"),v.text("audioTrack"),v.text("narrationTrack"),"audio/narration.wav")
            return v["intermediates"]?.jsonArray.orEmpty().map{it.jsonPrimitive.content}.filter{it.startsWith("audio/segments/") || it.startsWith("audio/encoded/") || it.startsWith("frames/") || (it.startsWith("exports/") && it.endsWith(".part"))}.map{file(it)}.filter{it.isFile && it.relativeTo(directory).invariantSeparatorsPath !in keep}.distinct()
        }
        fun cleanupDigest():String=sha256(buildJsonObject{
            val output=load().text("output");put("output",output);if(output.isNotBlank()){put("outputBytes",file(output).length());put("outputModified",file(output).lastModified())};put("files",JsonArray(intermediates().sortedBy{it.path}.map{f->
                buildJsonObject{put("path",f.relativeTo(directory).invariantSeparatorsPath);put("bytes",f.length());put("modified",f.lastModified())}
            }))
        }.toString().toByteArray())
        fun intermediate(relative:String){val v=load();val paths=v["intermediates"]?.jsonArray.orEmpty().map{it.jsonPrimitive.content};patch("intermediates" to JsonArray((paths+relative).distinct().map(::JsonPrimitive)))}
    }
    internal suspend fun saveSfx(id:String,recipe:JsonObject):JsonObject=use(id){
        val bytes=recipe.toString().toByteArray()
        require(bytes.size<=VideoSfx.MAX_RECIPE_BYTES){"音效配方超过128KiB"}
        val parsed=VideoSfx.parse(recipe)
        val sentences=project().sentences.mapTo(hashSetOf()){it.id}
        require(parsed.triggers.all{it.sentence==null || it.sentence in sentences}){"触发点引用了不存在的句子"}
        val target=file(VideoSfx.PATH)
        target.parentFile!!.mkdirs()
        val part=fresh("audio/sfx","json.part")
        try{
            part.writeBytes(bytes)
            Files.move(part.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        }finally{part.delete()}
        // Keep the prior tracks on disk but require a successful new merge even for an identical recipe write.
        patch("audioMixSfxDigest" to JsonPrimitive("stale"),"output" to JsonPrimitive(""),"cleanupPending" to JsonPrimitive(false))
        buildJsonObject {
            put("path",VideoSfx.PATH);put("digest",sha256(bytes));put("sounds",parsed.sounds.size);put("triggers",parsed.triggers.size)
            put("next","video_audio_merge")
        }
    }

    suspend fun create(title:String,request:String,format:VideoFormat=VideoFormat(),contextTitle:String="",userText:String=""):VideoProject=withContext(Dispatchers.IO){workspace.mutex.withLock{
        require(title.length<=160 && request.length<=32000)
        val id="video-"+UUID.randomUUID().toString().replace("-","").take(16)
        val displayTitle=VideoProjectNames.choose(title,request,userText,contextTitle,id)
        val directory=workspace.project(id);check(!directory.exists() && directory.mkdir())
        val h=Handle(directory)
        for(name in listOf("code","script","audio/takes","audio/segments","audio/sfx","frames","graphics","exports"))h.file(name).mkdirs()
        h.save(buildJsonObject{put("schema",1);put("kind","video");put("id",id);put("title",displayTitle);put("request",request);put("format",format.json());put("revision",1);put("phase","DRAFT");put("sentences",JsonArray(emptyList()));put("durationUs",0);put("output","");put("cleanupPending",false);put("intermediates",JsonArray(emptyList()))})
        h.write("code/scene.js",VideoTemplates.scene.toByteArray())
        h.write("README.md",("# $displayTitle\n\n需求：$request\n\n文案：script/script.json；画面代码：code/scene.js；逐句原始配音：audio/takes；标准音频：audio/segments；音效配方：audio/sfx/sfx.json（可选）；完整纯配音与混音：audio/*.wav（见 video-project.json 的 narrationTrack 和 audioTrack，修改音效后需重新合并）；关键帧：frames；成片：exports。\n\n默认${format.width}×${format.height} / ${format.fps}fps。先在对话或视频页面确认文案再生成音频，合并后按timeline.json中的准确微秒时间制作画面。renderFrame接收帧号与时间，不能依赖墙钟或requestAnimationFrame。\n").toByteArray())
        h.project()
    }}
    data class TrashEntry(val token:String,val title:String)
    suspend fun trash(id:String):String=withContext(Dispatchers.IO){workspace.mutex.withLock{
        require(id.matches(Regex("video-[a-f0-9]{16}")))
        workspace.trashLocked(id,true)
    }}
    private fun trashTitle(dir: File) = runCatching { Handle(dir).load().text("title") }.getOrDefault("")
    internal suspend fun trashRows() = workspace.trashRows(ProjectTrash.Kind.VIDEO, ::trashTitle)
    internal suspend fun previewTrash(selection: ProjectTrash.Entry?) = workspace.previewTrash(ProjectTrash.Kind.VIDEO, selection, ::trashTitle)
    // Callers taking a confirmed action hold VideoStudio.whileIdle before acquiring workspace.mutex.
    internal suspend fun purgeTrash(preview: ProjectTrash.Preview) = workspace.purgeTrash(ProjectTrash.Kind.VIDEO, preview, ::trashTitle)
    internal suspend fun restoreTrash(entry: ProjectTrash.Entry) = workspace.restoreTrash(ProjectTrash.Kind.VIDEO, entry)
    suspend fun trashed():List<TrashEntry> = trashRows().map { TrashEntry(it.token, it.title) }
    suspend fun restore(token:String):String=withContext(Dispatchers.IO){workspace.mutex.withLock{
        require(token.dropLast(38).matches(Regex("video-[a-f0-9]{16}")))
        workspace.restoreLocked(token,true)
    }}
    suspend fun list():List<VideoProject> = withContext(Dispatchers.IO){workspace.mutex.withLock{
        workspace.root().listFiles().orEmpty().filter{it.name.matches(Regex("video-[a-f0-9]{16}")) && it.isDirectory && !Files.isSymbolicLink(it.toPath())}.mapNotNull{runCatching{Handle(it).project()}.getOrNull()}.sortedBy{it.title}
    }}
    suspend fun get(id:String)=use(id){project()}
    suspend fun script(id:String,sentences:List<String>):VideoProject=use(id){
        require(sentences.isNotEmpty() && sentences.size<=300 && sentences.all{it.isNotBlank() && it.length<=2000}){"文案须包含1–300句，每句不超过2000字"}
        val rows=sentences.mapIndexed{i,text->VideoSentence("s${i+1}",text.trim()).json()}
        approvals.edit().remove(id).commit()
        patch("sentences" to JsonArray(rows),"revision" to JsonPrimitive(load().number("revision",1)+1),"phase" to JsonPrimitive("AWAITING_SCRIPT_CONFIRMATION"),"durationUs" to JsonPrimitive(0),"output" to JsonPrimitive(""),"cleanupPending" to JsonPrimitive(false))
        write("script/script.json",JsonArray(rows).toString().toByteArray());write("script/script.md",sentences.mapIndexed{i,s->"${i+1}. $s"}.joinToString("\n\n").toByteArray());project()
    }
    /** Called by direct UI actions or the host-verified chat consent service. */
    suspend fun confirmFromUi(id:String,expectedRevision:Int,expectedDigest:String)=use(id){
        check(load().number("revision")==expectedRevision.toLong() && digest()==expectedDigest){"文案已变化，请重新阅读"};require(project().sentences.isNotEmpty())
        check(approvals.edit().putString(id,confirmationKey()).commit());patch("phase" to JsonPrimitive("SCRIPT_CONFIRMED"));project()
    }
    suspend fun saveCode(id:String,source:String)=use(id){
        require(source.length in 20..1_000_000 && source.contains("renderFrame")){"代码须声明 async function renderFrame(stage)"}
        write("code/scene.js",source.toByteArray());patch("codeSha256" to JsonPrimitive(sha256(source.toByteArray())),"output" to JsonPrimitive(""),"cleanupPending" to JsonPrimitive(false));project()
    }
    suspend fun cleanupFromUi(id:String,delete:Boolean,expectedDigest:String?=null)=use(id){
        if(expectedDigest!=null)check(cleanupDigest()==expectedDigest){"清理清单或成片已变化，请重新预览并确认"}
        check(load().flag("cleanupPending") && project().output.isNotBlank())
        val candidates=intermediates();if(delete)candidates.forEach{checked->check(checked.delete()){"无法删除 ${checked.name}"}}
        patch("cleanupPending" to JsonPrimitive(false),"cleanupDecision" to JsonPrimitive(if(delete)"DELETE_GENERATED_INTERMEDIATES" else "KEEP_ALL"));project()
    }
}

internal object VideoTemplates{
    val scene="""
// Canvas 2D + WebGL composition. Each call must fully render the requested frame.
// stage: canvas, ctx, glCanvas, frame, time (seconds), duration (seconds), width,
// height, fps, segments [{id,text,startUs,endUs}], loadImage(relativeProjectPath).
async function renderFrame(stage) {
  const {ctx,width:w,height:h,time,duration,segments}=stage;
  const g=ctx.createLinearGradient(0,0,w,h);g.addColorStop(0,'#101b46');g.addColorStop(1,'#4a237b');
  ctx.fillStyle=g;ctx.fillRect(0,0,w,h);
  const current=segments.find(s=>time*1e6>=s.startUs && time*1e6<s.endUs);
  ctx.fillStyle='#ffffff';ctx.font='bold 64px sans-serif';ctx.textAlign='center';
  const text=current?current.text:' ';
  const chars=Array.from(text),lines=[];let line='';
  for(const ch of chars){if(ctx.measureText(line+ch).width>w*0.82){lines.push(line);line=ch;}else line+=ch;}
  if(line)lines.push(line);
  lines.forEach((s,i)=>ctx.fillText(s,w/2,h/2+(i-(lines.length-1)/2)*86));
  ctx.fillStyle='#9fc8ff';ctx.fillRect(w*0.09,h*0.88,w*0.82*Math.min(1,time/duration),8);
}
""".trimIndent()
}
