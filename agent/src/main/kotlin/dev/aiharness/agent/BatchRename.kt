package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.serialization.json.*

/** In-place names only, no cycles or replacement. Journal is saved before first move. */
class BatchRename(private val fs:SafeFileSystem){
    private val state get()=File(fs.workspace.canonicalFile,".tool-state/rename").apply{check(mkdirs() || isDirectory)}
    val definitions=listOf(
        tool("rename_plan","预览path目录直接子文件的批量重命名：find/replace为字面替换，prefix/suffix加在主文件名，保留扩展名；可number_start编号。最多1000文件/256MiB，不递归，不覆盖；返回plan_id及完整映射。",true){plan(it)},
        tool("rename_apply","执行rename_plan的plan_id，重新核对文件内容/时间和冲突；不覆盖，返回整批undo_token。",false){apply(it.str("plan_id"))},
        tool("rename_undo","按undo_token整批撤销重命名；全量冲突检查，中断可重试。",false){undo(it.str("undo_token"))}
    )
    private fun tool(name:String,desc:String,read:Boolean,action:(JsonObject)->ToolResult)=ToolDefinition(ToolSchema(name,desc,PARAMS),read,false,ToolExecutor{raw->synchronized(LOCK){runCatching{action(Json.parseToJsonElement(raw).jsonObject)}.getOrElse{ToolResult(it.message?:"重命名失败",true)}}})
    private fun record(id:String):File{require(Regex("[a-f0-9-]{36}").matches(id));return File(state,"$id.json")}
    fun hasToken(id:String)=runCatching{record(id).isFile}.getOrDefault(false)
    private fun load(id:String)=Json.parseToJsonElement(record(id).readText()).jsonObject
    private fun save(id:String,p:JsonObject){val tmp=File(state,"$id.tmp");tmp.writeText(p.toString());Files.move(tmp.toPath(),record(id).toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE)}
    private fun status(id:String,p:JsonObject,s:String)=save(id,JsonObject(p+mapOf("status" to JsonPrimitive(s))))
    fun approvalSummary(id:String):String=synchronized(LOCK){val p=load(id);"批量重命名：${p.str("root")}\n不覆盖；整批可撤销\n"+p["items"]!!.jsonArray.joinToString("\n"){val item=it.jsonObject;"${item.str("source")} -> ${item.str("destination")}"}}
    private fun plan(a:JsonObject):ToolResult {
        val root=fs.resolve(a.str("path"));require(root.isDirectory && !Files.isSymbolicLink(root.toPath())){"path须为目录"}
        val children=(root.listFiles()?:error("目录不可列举")).filter{it.isFile && !it.name.startsWith(".")}.sortedBy{it.name}
        require(children.size in 1..1000){"目录须有1..1000个可重命名文件"}
        val find=a.str("find");val replacement=a.str("replace");val prefix=a.str("prefix");val suffix=a.str("suffix");val start=a["number_start"]?.jsonPrimitive?.longOrNull
        require(start==null || start in 0..999999){"number_start须为0..999999"};require(find.isNotEmpty() || prefix.isNotEmpty() || suffix.isNotEmpty() || start!=null){"至少指定find、prefix、suffix或number_start"}
        var bytes=0L
        val items=children.mapIndexedNotNull{index,entry->
            require(!Files.isSymbolicLink(entry.toPath())){"拒绝符号链接"};val src=fs.mutable(entry.path);bytes+=src.length();require(bytes<=256L*1024*1024){"整批最多256MiB"}
            val stem=if(find.isEmpty())src.nameWithoutExtension else src.nameWithoutExtension.replace(find,replacement)
            val name=prefix+(start?.let{"${it+index}_"}?:"")+stem+suffix+(if(src.extension.isEmpty())"" else ".${src.extension}")
            require(name.isNotBlank() && name !in setOf(".","..") && name.none{it=='/' || it=='\\' || it=='\u0000' || it=='\n' || it=='\r'} && name.toByteArray().size<=240){"非法或过长文件名"}
            val dst=fs.mutable(File(root,name).path);require(dst.parentFile==root){"目标须在原目录"}
            if(dst==src)null else {require(!dst.exists()){"目标已存在（不支持覆盖或循环重命名）：$name"};buildJsonObject{put("source",src.path);put("destination",dst.path);put("sha256",FileOperations.hash(src));put("modified",src.lastModified())}}
        }
        require(items.isNotEmpty()){"没有名称变化"};require(items.map{it.str("destination").lowercase(java.util.Locale.ROOT)}.distinct().size==items.size){"计划目标重名"}
        val id=UUID.randomUUID().toString();save(id,buildJsonObject{put("root",root.path);put("status","planned");put("items",JsonArray(items))})
        return ToolResult("plan_id=$id\n"+approvalSummary(id))
    }
    private fun apply(id:String):ToolResult {
        val p=load(id);require(p.str("status")=="planned"){"计划已执行或中断；请撤销或重新规划"};val items=p["items"]!!.jsonArray.map{it.jsonObject}
        items.forEach{item->val src=fs.mutable(item.str("source"));val dst=fs.mutable(item.str("destination"));require(src.exists()){"RENAME_SOURCE_NOT_FOUND：源文件不存在：${src.path}；请重新规划"};require(src.isFile){"RENAME_SOURCE_NOT_FILE：源不是文件：${src.path}"};require(!dst.exists()){"RENAME_TARGET_EXISTS：目标已存在：${dst.path}；未覆盖"};require(FileOperations.hash(src)==item.str("sha256")){"RENAME_SOURCE_CONTENT_CHANGED：源内容已变化：${src.path}"};require(src.lastModified()==item.num("modified")){"RENAME_SOURCE_TIME_CHANGED：源修改时间已变化：${src.path}"}}
        status(id,p,"executing")
        try{items.forEach{Files.move(fs.mutable(it.str("source")).toPath(),fs.mutable(it.str("destination")).toPath())};status(id,p,"applied")}
        catch(e:Exception){return ToolResult("重命名中断：${e.message}；用rename_undo恢复\nundo_token=$id",true)}
        return ToolResult("重命名完成 count=${items.size}\nundo_token=$id")
    }
    fun undo(id:String):ToolResult=synchronized(LOCK){
        val p=load(id);require(p.str("status") in setOf("executing","applied","undoing")){"计划未执行或已撤销"}
        val moved=p["items"]!!.jsonArray.map{it.jsonObject}.filter{item->val src=fs.mutable(item.str("source"));val dst=fs.mutable(item.str("destination"));if(!src.exists() && dst.isFile && FileOperations.hash(dst)==item.str("sha256"))true else {require(src.isFile && !dst.exists() && FileOperations.hash(src)==item.str("sha256")){"撤销冲突，未覆盖：${src.path}"};false}}
        status(id,p,"undoing")
        try{moved.reversed().forEach{Files.move(fs.mutable(it.str("destination")).toPath(),fs.mutable(it.str("source")).toPath())};status(id,p,"undone")}
        catch(e:Exception){return@synchronized ToolResult("撤销中断，可同token重试：${e.message}\nundo_token=$id",true)}
        ToolResult("已整批恢复 ${moved.size} 文件")
    }
    companion object{private val LOCK=Any();const val PARAMS="""{"type":"object","properties":{"path":{"type":"string"},"find":{"type":"string"},"replace":{"type":"string"},"prefix":{"type":"string"},"suffix":{"type":"string"},"number_start":{"type":"integer"},"plan_id":{"type":"string"},"undo_token":{"type":"string"}}}"""}
}
