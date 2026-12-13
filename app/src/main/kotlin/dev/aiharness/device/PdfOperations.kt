package dev.aiharness.device

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import dev.aiharness.agent.*
import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.*

/** Local PDF composition. Original bytes stay untouched, output is a new file with undo. */
class PdfOperations(context:Context,private val fs:SafeFileSystem,private val files:FileOperations){
    init{PDFBoxResourceLoader.init(context.applicationContext)}
    val definitions=listOf(
        tool("pdf_merge","本地按paths顺序合并PDF到新destination（.pdf）；2..20份、总40MiB/200页，不覆盖，保留原文件并返回undo_token；不保留数字签名有效性。",MERGE){merge(it)},
        tool("pdf_split","本地从path PDF提取pages（从1开始，如1-3,5），按指定顺序输出一份新destination PDF；拒绝重复/逆序区间，源PDF最多40MiB、总页数不限；输出最多200页；不覆盖，返回undo_token；不是逐页输出多份。",SPLIT){split(it)}
    )
    private fun tool(name:String,desc:String,schema:String,action:(JsonObject)->ToolResult)=ToolDefinition(ToolSchema(name,desc,schema),false,false,ToolExecutor{raw->synchronized(LOCK){runCatching{action(Json.parseToJsonElement(raw).jsonObject)}.getOrElse{ToolResult(it.message?:"PDF处理失败",true)}}})
    private fun input(path:String):File {
        require(path.isNotBlank()){ "PDF_PATH_REQUIRED：缺少输入path" }
        return fs.resolve(path).also{file->
            require(file.exists()){ "PDF_NOT_FOUND：输入文件不存在，可能已删除或路径拼写错误：${file.path}" }
            require(file.isFile){ "PDF_NOT_FILE：输入路径不是普通文件：${file.path}" }
            require(file.canRead()){ "PDF_UNREADABLE：输入文件不可读：${file.path}" }
            require(file.extension.equals("pdf",true)){ "PDF_FORMAT_REQUIRED：输入扩展名须为.pdf：${file.name}" }
            require(file.length()>0){ "PDF_EMPTY：输入PDF为0字节：${file.path}" }
            require(file.length()<=40L*1024*1024){ "PDF_TOO_LARGE：输入PDF为${file.length()} B，单文件最多40MiB" }
        }
    }
    private fun output(a:JsonObject,write:(File)->Int):ToolResult {
        val dst=fs.mutable(a.s("destination"));require(!dst.exists() && dst.extension.equals("pdf",true)){"destination须为不存在的.pdf文件"};require(dst.parentFile!!.isDirectory){"输出父目录须存在"}
        val tmp=File.createTempFile(".pdf-output-",".tmp",dst.parentFile)
        try{val pages=write(tmp);require(tmp.length()<=80L*1024*1024){"输出超过80MiB"};Files.move(tmp.toPath(),fs.mutable(dst.path).toPath())
            return try{ToolResult("已生成PDF pages=$pages path=${dst.path}\nundo_token=${files.recordCreated(dst.path)}")}catch(e:Exception){dst.delete();throw e}
        }finally{tmp.delete()}
    }
    private fun merge(a:JsonObject):ToolResult {
        val paths=a["paths"]?.jsonArray?.map{input(it.jsonPrimitive.content)}?:error("缺少paths")
        require(paths.size in 2..20 && paths.sumOf{it.length()}<=40L*1024*1024){"合并须2..20份、总40MiB以内"}
        return output(a){tmp->PDDocument().use{out->var pages=0;val merger=PDFMergerUtility();paths.forEach{f->PDDocument.load(f,MemoryUsageSetting.setupTempFileOnly()).use{doc->require(!doc.isEncrypted){"不处理加密PDF"};pages+=doc.numberOfPages;require(pages in 1..200){"合并最多200页"};merger.appendDocument(out,doc)}};out.save(tmp);pages}}
    }
    private fun split(a:JsonObject):ToolResult {
        val source=input(a.s("path"));return output(a){tmp->PDDocument.load(source,MemoryUsageSetting.setupTempFileOnly()).use{doc->require(!doc.isEncrypted){"不处理加密PDF"};require(doc.numberOfPages>0){"PDF没有页面"};val pages=pageNumbers(a.s("pages"),doc.numberOfPages);PDDocument().use{out->pages.forEach{val page=doc.getPage(it-1);out.importPage(page).also{copy->copy.resources=page.resources;copy.mediaBox=page.mediaBox;copy.cropBox=page.cropBox;copy.rotation=page.rotation}};out.save(tmp)};pages.size}}
    }
    companion object {
        private val LOCK=Any()
        fun pageNumbers(expression:String,total:Int):List<Int> = PdfPages.select(expression,total,200,defaultAll=false)
        const val MERGE="""{"type":"object","properties":{"paths":{"type":"array","items":{"type":"string"}},"destination":{"type":"string"}},"required":["paths","destination"]}"""
        const val SPLIT="""{"type":"object","properties":{"path":{"type":"string"},"pages":{"type":"string"},"destination":{"type":"string"}},"required":["path","pages","destination"]}"""
    }
}
