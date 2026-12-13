package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.*

/** Durable plans; verified cross-volume transfer with recoverable duplicate state after interruption. */
class DirectoryArchive(
    private val fs: SafeFileSystem,
    private val mover: VerifiedFileMove = VerifiedFileMove(),
    private val onSourceMoved: (File) -> Unit = {},
) {
    private val lock=Any()
    private val state get()=File(fs.workspace,".tool-state/archive").apply{mkdirs()}
    val definitions=listOf(
        tool("archive_plan","只读扫描path，生成按扩展名/修改月份分组的归档计划；destination须是外部新目录。返回plan_id，最多4096文件/256MiB。",true){plan(it)},
        tool("archive_apply","执行已预览plan_id的归档计划；L1确认，不覆盖；返回整批undo_token。中断后可archive_undo恢复。",false){apply(it.str("plan_id"))},
        tool("archive_undo","按undo_token整批恢复归档；先检查所有文件冲突，拒绝覆盖。",false){undo(it.str("undo_token"))},
    )
    private fun tool(name:String,desc:String,read:Boolean,action:(JsonObject)->ToolResult)=ToolDefinition(ToolSchema(name,desc,PARAMS),read,false,ToolExecutor{raw->synchronized(lock){runCatching{action(Json.parseToJsonElement(raw).jsonObject)}.getOrElse{ToolResult(it.message?:"归档失败",true)}}})
    private fun record(id:String):File {require(Regex("[a-f0-9-]{36}").matches(id));return File(state,"$id.json")}
    private fun load(id:String)=Json.parseToJsonElement(record(id).readText()).jsonObject
    private fun save(id:String,value:JsonObject){val target=record(id);val tmp=File(state,"$id.tmp");tmp.writeText(value.toString());Files.move(tmp.toPath(),target.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE)}
    private fun setStatus(id:String,value:JsonObject,status:String)=save(id,JsonObject(value+mapOf("status" to JsonPrimitive(status))))
    fun hasToken(token:String)=runCatching{record(token).isFile}.getOrDefault(false)
    fun approvalSummary(id:String):String=synchronized(lock){val plan=load(id);"归档源：${plan.str("source")}\n目标：${plan.str("destination")}\n文件数：${plan["items"]!!.jsonArray.size}\n总字节：${plan.num("bytes")}\n分组：扩展名 / 修改年月 / 原相对路径\n不覆盖；整批撤销token=$id"}
    private fun plan(a:JsonObject):ToolResult {
        val src=fs.resolve(a.str("path"));val dst=fs.mutable(a.str("destination"))
        require(src.isDirectory && !dst.exists()){"源须为目录，目标须不存在"};require(!SafeFileSystem.contains(src,dst) && !SafeFileSystem.contains(dst,src)){"归档目标不能与源目录嵌套"}
        val items=mutableListOf<JsonObject>();var bytes=0L
        src.walkTopDown().onEnter{dir->require(!Files.isSymbolicLink(dir.toPath())){"拒绝目录符号链接"};runCatching{fs.resolve(dir.path)}.isSuccess}.onFail{file,error->throw java.io.IOException("归档源目录不可访问：${file.path}",error)}.forEach{entry->
            require(!Files.isSymbolicLink(entry.toPath())){"拒绝符号链接 ${entry.name}"}
            if(entry.isFile){val f=fs.mutable(entry.path);require(items.size<4096){"请缩小目录：最多4096个文件"};bytes+=f.length();require(bytes<=256L*1024*1024){"请分批归档：单批256MiB"}
                val ext=f.extension.lowercase().replace(Regex("[^a-z0-9_-]"),"_").take(32).ifBlank{"no_extension"}
                val month=DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(f.lastModified()))
                val target=fs.mutable(File(dst,"$ext/$month/${f.relativeTo(src).path}").path)
                items+=buildJsonObject{put("source",f.path);put("destination",target.path);put("sha256",FileOperations.hash(f));put("modified",f.lastModified());put("bytes",f.length())}
            }
        }
        require(items.isNotEmpty()){"目录中没有可归档文件"}
        val id=UUID.randomUUID().toString();val value=buildJsonObject{put("status","planned");put("source",src.path);put("destination",dst.path);put("bytes",bytes);put("created_at",System.currentTimeMillis());put("items",JsonArray(items))}
        save(id,value)
        return ToolResult("plan_id=$id\n"+approvalSummary(id)+"\n"+items.take(100).joinToString("\n"){"${it.str("source")} -> ${it.str("destination")}"}+if(items.size>100)"\n预览显示前100项；完整计划已持久化" else "")
    }
    private fun apply(id:String):ToolResult {
        val plan=load(id);require(plan.str("status")=="planned"){"计划已执行或中断，请用archive_undo"}
        val dst=fs.mutable(plan.str("destination"));require(!dst.exists()){"目标目录已出现，请重新规划"}
        val items=plan["items"]!!.jsonArray.map{it.jsonObject}
        items.forEach{item->val src=fs.mutable(item.str("source"));val target=fs.mutable(item.str("destination"));require(src.isFile && !target.exists() && FileOperations.hash(src)==item.str("sha256") && src.lastModified()==item.num("modified")){"文件变化，请重新规划：${src.path}"}}
        setStatus(id,plan,"executing")
        try{items.forEach{item->val src=fs.mutable(item.str("source"));val target=fs.mutable(item.str("destination"));require(target.parentFile!!.mkdirs() || target.parentFile!!.isDirectory);require(!target.exists());mover.move(src,target,item.str("sha256"),item.num("modified"));notifySourceMoved(src)};setStatus(id,plan,"applied")}
        catch(e:Exception){return ToolResult("归档中断：${e.message}；原位/目标文件保留，运行archive_undo恢复\nundo_token=$id",true)}
        return ToolResult("已归档 ${items.size} 文件；源空目录保留\nundo_token=$id")
    }
    // A playback observer must never change the outcome of an already committed file move.
    private fun notifySourceMoved(source: File) { runCatching { onSourceMoved(source) } }

    fun undo(token:String):ToolResult=synchronized(lock){
        val plan=load(token);require(plan.str("status") in setOf("applied","executing","undoing")){"计划未执行或已撤销"}
        val items=plan["items"]!!.jsonArray.map{it.jsonObject};val moved=items.filter{item->
            val src=fs.mutable(item.str("source"));val dst=fs.mutable(item.str("destination"));val hash=item.str("sha256")
            if(dst.isFile && FileOperations.hash(dst)==hash && (!src.exists() || src.isFile && FileOperations.hash(src)==hash))true
            else {require(src.isFile && !dst.exists() && FileOperations.hash(src)==hash){"归档撤销冲突，未覆盖：${src.path}"};false}
        }
        setStatus(token,plan,"undoing")
        try{moved.reversed().forEach{item->val src=fs.mutable(item.str("source"));val dst=fs.mutable(item.str("destination"));src.parentFile!!.mkdirs();if(src.exists()){require(src.isFile && FileOperations.hash(src)==item.str("sha256"));check(dst.delete()){"归档副本无法删除：${dst.path}"}}else {val staged=mover.staging(src,item.str("sha256"));if(staged.exists() && (!staged.isFile || FileOperations.hash(staged)!=item.str("sha256")))mover.removeStaging(src,item.str("sha256"));mover.move(dst,src,item.str("sha256"),item.num("modified"))}}}
        catch(e:Exception){return@synchronized ToolResult("撤销中断，可使用同一token重试：${e.message}\nundo_token=$token",true)}
        items.forEach{item->val src=fs.mutable(item.str("source"));require(src.isFile && FileOperations.hash(src)==item.str("sha256")){"归档源变化，临时副本保留：${src.path}"};mover.removeStaging(fs.mutable(item.str("destination")),item.str("sha256"));mover.removeStaging(src,item.str("sha256"))}
        val root=fs.mutable(plan.str("destination"))
        val directories=items.flatMap{item->generateSequence(File(item.str("destination")).parentFile){it.parentFile}.takeWhile{SafeFileSystem.contains(root,it)}.toList()}.distinctBy{it.path}.sortedByDescending{it.path.length}
        directories.forEach{dir->if(runCatching{fs.mutable(dir.path)}.isSuccess && dir.listFiles()?.isEmpty()==true)dir.delete()}
        setStatus(token,plan,"undone");ToolResult("整批撤销完成，已恢复 ${moved.size} 文件")
    }
    companion object{val PARAMS="""{"type":"object","properties":{"path":{"type":"string"},"destination":{"type":"string"},"plan_id":{"type":"string"},"undo_token":{"type":"string"}}}"""}
}
