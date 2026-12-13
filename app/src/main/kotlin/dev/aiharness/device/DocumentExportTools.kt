package dev.aiharness.device

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.*
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.workspace.WorkspaceStore
import dev.aiharness.core.markdown.markdownPlainText
import dev.aiharness.feature.workspace.SimpleDocxWriter
import dev.aiharness.feature.workspace.SimplePdfWriter
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

@Singleton
class DocumentExportTools @Inject constructor(@ApplicationContext private val context:Context,private val workspace:WorkspaceStore){
    private val files by lazy { androidFileOperations(SafeFileSystem(File(context.filesDir, "agent-files"))) }

    val definition=ToolDefinition(
        schema=ToolSchema("doc_export","将工作区Markdown文档本地排版导出为md/txt/docx/pdf。Word/PDF保留标题层级、粗斜体、链接、列表、引用、代码和表格；图片以替代文本及来源链接保留。返回真实文件路径，不会发送给外部服务。", """{"type":"object","properties":{"document":{"type":"string","description":"doc_read返回的文档ID或标题"},"format":{"type":"string","enum":["md","txt","docx","pdf"],"default":"md"}},"required":["document"],"additionalProperties":false}"""),
        isReadOnly=false,isConcurrencySafe=false,
        executor=ToolExecutor{raw->withContext(Dispatchers.IO){
            val args=Json.parseToJsonElement(raw).jsonObject
            val ref=args["document"]?.jsonPrimitive?.content ?: error("缺少document")
            val format=args["format"]?.jsonPrimitive?.content ?: "md"
            require(format in setOf("md","txt","docx","pdf")){"不支持的导出格式"}
            val doc=workspace.readDoc(ref) ?: error("文档不存在")
            val bytes=when(format){"docx"->SimpleDocxWriter.write(doc.content);"pdf"->SimplePdfWriter.write(doc.title,doc.content);"txt"->markdownPlainText(doc.content).toByteArray(Charsets.UTF_8);else->doc.content.toByteArray(Charsets.UTF_8)}
            val safe=doc.title.removeSuffix(".md").replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"),"_").take(80).ifBlank{"document"}
            val output = if (format == "pdf" || format == "docx") {
                files.publishDocumentExport(doc.title, format, bytes)
            } else {
                val path = files.fs.mutable("exports/$safe-${UUID.randomUUID().toString().take(8)}.$format")
                check(path.parentFile.isDirectory || path.parentFile.mkdirs())
                Files.newOutputStream(path.toPath(), CREATE_NEW, WRITE).use { it.write(bytes) }
                path
            }
            ToolResult(buildJsonObject{put("document",doc.id);put("format",format);put("path",output.absolutePath);put("bytes",output.length())}.toString())
        }},
        approvalLevel={2},approvalSummary={"将工作区文档导出到应用本地目录；不上传、不覆盖现有文件。"},
    )
}
