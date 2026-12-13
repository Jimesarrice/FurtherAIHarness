package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import kotlinx.serialization.json.*

/** Bounded local reads; never deletes duplicates or applies a text patch. */
class FileUtilities(private val fs:SafeFileSystem){
    val definitions=listOf(
        tool("file_duplicates","只读递归查重：path目录按大小分组后以SHA-256核验，最多4096文件/256MiB。返回重复组与可节约字节，不删除；隐藏目录/符号链接跳过。",DUP){duplicates(it)},
        tool("text_diff","本地UTF-8逐行比较path和other_path；每文件256KiB/1000行；返回带行号的equal/add/remove序列，CRLF按LF比较，不写文件。",DIFF){diff(it)}
    )
    private fun tool(name:String,desc:String,schema:String,action:(JsonObject)->ToolResult)=ToolDefinition(ToolSchema(name,desc,schema),true,false,ToolExecutor{raw->runCatching{action(Json.parseToJsonElement(raw).jsonObject)}.getOrElse{ToolResult(it.message?:"比较失败",true)}})
    private fun duplicates(a:JsonObject):ToolResult {
        val root=fs.resolve(a.str("path"));require(root.isDirectory){"path须为目录"}
        val files=mutableListOf<File>();var bytes=0L;var skipped=0
        root.walkTopDown().onEnter{d->if(d!=root && (d.name.startsWith(".") || Files.isSymbolicLink(d.toPath()) || runCatching{fs.resolve(d.path)}.isFailure)){skipped++;false}else true}.onFail{f,e->throw java.io.IOException("目录不可列举：${f.path}",e)}.forEach{f->
            if(f.isFile){if(Files.isSymbolicLink(f.toPath()) || f.name.startsWith(".")){skipped++}else{fs.resolve(f.path);require(files.size<4096){"最多4096文件，请缩小目录"};bytes+=f.length();require(bytes<=256L*1024*1024){"扫描总量超过256MiB，请缩小目录"};files+=f}}
        }
        var saved=0L
        val groups=files.groupBy{it.length()}.values.filter{it.size>1}.flatMap{sameSize->sameSize.groupBy{f->val size=f.length();val time=f.lastModified();val hash=FileOperations.hash(f);require(f.length()==size && f.lastModified()==time){"扫描中文件变化，请重试"};hash}.mapNotNull{(hash,group)->if(group.size<2)null else buildJsonObject{val size=group.first().length();saved+=size*(group.size-1);put("sha256",hash);put("bytes_each",size);put("paths",JsonArray(group.map{JsonPrimitive(it.canonicalPath)}))}}}
        return ToolResult(buildJsonObject{put("scanned_files",files.size);put("scanned_bytes",bytes);put("skipped",skipped);put("potential_savings_bytes",saved);put("groups",JsonArray(groups));put("action","report_only; no deletion")}.toString())
    }
    private fun text(path:String):List<String>{val f=fs.resolve(path);require(f.isFile && f.length()<=256*1024){"文本须为文件且不超过256KiB"};val data=f.inputStream().use{input->val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192);while(true){val n=input.read(buffer);if(n<0)break;require(out.size()+n<=256*1024){"文本超过256KiB"};out.write(buffer,0,n)};out.toByteArray()};val s=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();require(!s.contains('\u0000')){"不支持二进制文本"};return s.replace("\r\n","\n").split('\n').also{require(it.size<=1000){"最多1000行，请缩小文件"}}}
    private fun diff(a:JsonObject):ToolResult {
        val left=text(a.str("path"));val right=text(a.str("other_path"));val lcs=Array(left.size+1){IntArray(right.size+1)}
        for(i in left.indices.reversed())for(j in right.indices.reversed())lcs[i][j]=if(left[i]==right[j])1+lcs[i+1][j+1] else maxOf(lcs[i+1][j],lcs[i][j+1])
        var i=0;var j=0;var added=0;var removed=0
        val rows=mutableListOf<JsonObject>()
        while(i<left.size || j<right.size){val row=buildJsonObject{
            if(i<left.size && j<right.size && left[i]==right[j]){put("op","equal");put("old_line",i+1);put("new_line",j+1);put("text",left[i]);i++;j++}
            else if(j<right.size && (i==left.size || lcs[i][j+1]>=lcs[i+1][j])){put("op","add");put("new_line",j+1);put("text",right[j++]);added++}
            else{put("op","remove");put("old_line",i+1);put("text",left[i++]);removed++}
        };rows+=row}
        return ToolResult(buildJsonObject{put("identical",added==0 && removed==0);put("added_lines",added);put("removed_lines",removed);put("line_endings","CRLF normalized to LF");put("lines",JsonArray(rows))}.toString())
    }
    companion object{
        const val DUP="""{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""
        const val DIFF="""{"type":"object","properties":{"path":{"type":"string"},"other_path":{"type":"string"}},"required":["path","other_path"]}"""
    }
}
