package dev.aiharness.device

import android.content.Context
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.*
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.*

/** Explicit user-run acceptance fixture. Never reorganizes existing user directories. */
@Singleton
class FileFrameworkAcceptance @Inject constructor(@ApplicationContext private val context:Context,private val diagnostics:StorageDiagnostics,private val audit:ToolAuditStore,private val parser:LocalDocumentParser,private val index:LocalFileIndex,private val workspace:dev.aiharness.core.workspace.WorkspaceStore,private val db:dev.aiharness.core.data.db.AiHarnessDatabase,private val meetingFiles:MeetingFiles){
    suspend fun utilities(host:AndroidHostTools):String {
        val root=File(context.filesDir,"agent-files/utilities-${java.util.UUID.randomUUID()}").apply{check(mkdirs())}
        try{
        suspend fun call(name:String,a:JsonObject):ToolResult {val r=host.decorate(host.definitions().last{it.name==name}).executor.execute(a.toString());check(!r.isError){"$name: ${r.content}"};return r}
        val names=File(root,"names").apply{mkdir()};File(names,"照片一.txt").writeText("duplicate fixture");File(names,"照片二.txt").writeText("duplicate fixture")
        val dup=call("file_duplicates",buildJsonObject{put("path",names.path)});check(Json.parseToJsonElement(dup.content).jsonObject["groups"]!!.jsonArray.size==1)
        File(root,"before.txt").writeText("same\nold\n");File(root,"after.txt").writeText("same\nnew\n")
        val diff=call("text_diff",buildJsonObject{put("path",File(root,"before.txt").path);put("other_path",File(root,"after.txt").path)});check(Json.parseToJsonElement(diff.content).jsonObject["added_lines"]!!.jsonPrimitive.int==1)
        val plan=call("rename_plan",buildJsonObject{put("path",names.path);put("prefix","旅行-")});val id=plan.content.substringAfter("plan_id=").substringBefore('\n')
        call("rename_apply",buildJsonObject{put("plan_id",id)});check(File(names,"旅行-照片一.txt").readText()=="duplicate fixture")
        call("audit_undo",buildJsonObject{put("undo_token",id)});check(File(names,"照片一.txt").readText()=="duplicate fixture")
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context)
        val source=File(root,"source.pdf")
        com.tom_roush.pdfbox.pdmodel.PDDocument().use{doc->repeat(3){i->doc.addPage(com.tom_roush.pdfbox.pdmodel.PDPage().apply{rotation=i*90})};doc.save(source)}
        val split=call("pdf_split",buildJsonObject{put("path",source.path);put("pages","3,1");put("destination",File(root,"split.pdf").path)})
        com.tom_roush.pdfbox.pdmodel.PDDocument.load(File(root,"split.pdf")).use{check(it.numberOfPages==2 && it.getPage(0).rotation==180)}
        val merge=call("pdf_merge",buildJsonObject{put("paths",JsonArray(listOf(JsonPrimitive(source.path),JsonPrimitive(File(root,"split.pdf").path))));put("destination",File(root,"merged.pdf").path)})
        com.tom_roush.pdfbox.pdmodel.PDDocument.load(File(root,"merged.pdf")).use{check(it.numberOfPages==5)}
        call("audit_undo",buildJsonObject{put("undo_token",merge.content.substringAfter("undo_token="))});check(!File(root,"merged.pdf").exists())
        call("audit_undo",buildJsonObject{put("undo_token",split.content.substringAfter("undo_token="))});check(source.exists())
        val result=buildJsonObject{put("package",context.packageName);put("fixture",root.path);put("duplicates",true);put("text_diff",true);put("rename_apply_undo",true);put("pdf_split_order",true);put("pdf_merge",true);put("pdf_output_undo",true);put("local_only",true)}.toString()
        File(context.filesDir,"utilities-acceptance.json").writeText(result);return result
        }finally{LegacyFixtureCleanup.removeOwnedFixture(File(context.filesDir,"agent-files"),root,"utilities-")}
    }
    suspend fun defects(host:AndroidHostTools):String {
        val root=File(context.filesDir,"agent-files/v04-${java.util.UUID.randomUUID()}").apply{check(mkdirs())}
        try{
        val content="v04indexfixture 原文恢复验收"
        val file=File(root,"delete-中文.txt").apply{writeText(content)}
        suspend fun call(name:String,args:String):ToolResult {
            val result=host.decorate(host.definitions().last{it.name==name}).executor.execute(args)
            check(!result.isError){"$name: ${result.content}"};return result
        }
        val deleted=call("file_delete",buildJsonObject{put("path",file.path);put("to_trash",true)}.toString())
        val token=deleted.content.substringAfter("undo_token=");check(!file.exists())
        check(call("trash_list","{}").content.contains(token))
        call("audit_undo",buildJsonObject{put("undo_token",token)}.toString());check(file.readText()==content)
        val directory=File(root,"folder").apply{mkdir()};File(directory,"nested.txt").writeText(content)
        val dirDeleted=call("file_delete",buildJsonObject{put("path",directory.path)}.toString());check(!directory.exists())
        call("audit_undo",buildJsonObject{put("undo_token",dirDeleted.content.substringAfter("undo_token="))}.toString());check(File(directory,"nested.txt").readText()==content)
        val docTitle="v04-undo-${java.util.UUID.randomUUID()}"
        val create=host.decorate(dev.aiharness.agent.workspace.DocWriteTool(workspace).definition).executor.execute(buildJsonObject{put("title",docTitle);put("content","original")}.toString());check(!create.isError)
        val createToken=create.content.substringAfter("undo_token=")
        val edit=host.decorate(dev.aiharness.agent.workspace.DocEditTool(workspace).definition).executor.execute(buildJsonObject{put("id_or_title",docTitle);put("content","edited")}.toString());check(!edit.isError)
        val editToken=edit.content.substringAfter("undo_token=");check(audit.query().contains(editToken))
        call("audit_undo",buildJsonObject{put("undo_token",editToken)}.toString());check(workspace.readDoc(docTitle)?.content=="original")
        workspace.deleteDoc(workspace.readDoc(docTitle)!!.id)
        val indexed=call("index_build",buildJsonObject{put("path",root.path)}.toString());check(index.search(host.fs,"v04indexfixture").contains(file.canonicalPath))
        val oldRoute=host.route
        val sensitive=File(root,"银行-测试.txt").apply{writeText("银行 密码 仅本地")}
        try{host.route="cloud_allowed";val args=buildJsonObject{put("path",sensitive.path);put("engine","auto")}.toString();val tool=host.decorate(host.definitions().last{it.name=="doc_parse"});check(tool.approvalLevel!!.invoke(args)==0);check(tool.executor.execute(args).content.contains("仅本地"))}finally{host.route=oldRoute}
        var approvals=0;var selected=ApprovalMode.MANUAL
        val gate=ApprovalGate(Approver{_,_,_->approvals++;true},mode={selected})
        val read=ToolDefinition(dev.aiharness.core.engine.ToolSchema("read","","{}"),true,false,ToolExecutor{ToolResult("ok")})
        gate.decide(read,"{}");check(approvals==1);selected=ApprovalMode.AUTOMATIC;gate.decide(read.copy(approvalLevel={1}),"{}");check(approvals==1)
        gate.decide(read.copy(approvalLevel={2}),"{}");check(approvals==3);selected=ApprovalMode.FULL;gate.decide(read.copy(approvalLevel={3}),"{}");check(approvals==3)
        val result=buildJsonObject{put("package",context.packageName);put("fixture",root.path);put("file_delete_restore",true);put("directory_delete_restore",true);put("doc_undo_audit",true);put("approval_modes",true);put("sensitive_auto_local",true);put("index",indexed.content);put("status",index.status());put("create_token_recorded",Regex("[a-f0-9-]{36}").matches(createToken))}.toString()
        File(context.filesDir,"v04-defects-acceptance.json").writeText(result);return result
        }finally{LegacyFixtureCleanup.removeOwnedFixture(File(context.filesDir,"agent-files"),root,"v04-")}
    }
    suspend fun v05(host:AndroidHostTools):String {
        val id=java.util.UUID.randomUUID().toString()
        val root=File(context.filesDir,"agent-files/v05-$id").apply{check(mkdirs())}
        val oldRoute=host.route
        var recordingCreated=false
        try{
            suspend fun call(name:String,args:JsonObject):ToolResult {
                val tool = host.decorate(host.definitions().last { it.name == name })
                val raw = dev.aiharness.core.engine.ToolArguments.normalize(args.toString())
                if (name == "trash_purge_now") checkNotNull(tool.approvalSummary).invoke(raw)
                val result = tool.executor.execute(raw)
                check(!result.isError){"$name: ${result.content}"};return result
            }
            repeat(240){i->val sub=File(root,"batch-${i/20}").apply{mkdirs()};File(sub,"note-$i.txt").writeText("v05scaleindex 中文检索验证文档 第${i}份")}
            val scale=index.build(host.fs,root,parser);check(scale.contains("updated=240")){scale}
            check(index.search(host.fs,"中文检索验证").contains("note-"))
            check(index.build(host.fs,root,parser).contains("updated=0"))
            host.route="cloud_allowed"
            val sensitiveCases=listOf("银行-测试.txt" to "此文件应本地解析", "普通文档.txt" to "包含密码的文档仍应本地解析", "credential.pem" to "PRIVATE KEY fixture")
            for((name,text) in sensitiveCases){
                val file=File(root,name).apply{writeText(text)}
                val args=buildJsonObject{put("path",file.path);put("engine","auto")}.toString()
                val tool=host.decorate(host.definitions().last{it.name=="doc_parse"})
                check(tool.approvalLevel!!.invoke(args)==0){"敏感文件自动路由错误：$name"}
                val result=tool.executor.execute(args)
                check(!result.content.contains("云端失败") && !result.content.contains("已降级本地"))
                if(name.endsWith("txt"))check(!result.isError && result.content.contains(text) && result.content.contains("SENSITIVE_AUTO_LOCAL"))
                else check(result.isError && result.content.contains("未上传"))
                val explicit=buildJsonObject{put("path",file.path);put("engine","cloud")}.toString()
                check(tool.approvalLevel!!.invoke(explicit)==3){"显式敏感上传未升L3"}
            }
            // The file can change between classification and execution. Never escalate silently.
            val changed=File(root,"route-change.txt").apply{writeText("密码 fixture")}
            val changedArgs=buildJsonObject{put("path",changed.path);put("engine","auto")}.toString()
            val changedTool=host.decorate(host.definitions().last{it.name=="doc_parse"})
            check(changedTool.approvalLevel!!.invoke(changedArgs)==0);changed.writeText("benign replacement")
            val blocked=changedTool.executor.execute(changedArgs);check(blocked.isError && blocked.content.contains("未上传"))
            host.route=oldRoute
            // Batch-clear acceptance uses an isolated tool state, never the user's real trash.
            val isolated=File(root,"isolated-trash").apply{mkdirs()};val isolatedOps=androidFileOperations(SafeFileSystem(isolated))
            repeat(2){i->File(isolated,"$i.txt").writeText("clear fixture");val result=isolatedOps.definitions.first{it.name=="file_delete"}.executor.execute(buildJsonObject{put("path","$i.txt")}.toString());check(!result.isError)}
            val clearTokens=isolatedOps.trashEntries().map{it.token};check(clearTokens.size==2)
            val clearResult=isolatedOps.definitions.first{it.name=="trash_empty"}.executor.execute(buildJsonObject{put("confirm_permanent",true);put("expected_tokens",JsonArray(clearTokens.map{JsonPrimitive(it)}))}.toString())
            check(!clearResult.isError && isolatedOps.trashEntries().isEmpty())
            db.sessionDao().insert(dev.aiharness.core.data.db.SessionEntity(id,null,"V05 fixture",null,createdAt=System.currentTimeMillis(),updatedAt=System.currentTimeMillis()))
            recordingCreated=true;meetingFiles.create(id)
            meetingFiles.append(id,"fixture-speech","[00:00:01] 说话人1：v05 meeting consistency fixture",2000,speech=true)
            val tool=dev.aiharness.agent.workspace.MeetingReadTool(workspace)
            val byId=tool.run(buildJsonObject{put("id_or_title",id)}.toString());check(!byId.isError && byId.content.contains("v05 meeting consistency fixture"))
            val title="V05 meeting $id";db.sessionDao().rename(id,title,System.currentTimeMillis())
            check(workspace.readMeeting(title)?.id=="meeting-$id")
            check(workspace.listMeetings().count{it.id=="meeting-$id"}==1)
            workspace.updateMeetingSummary("meeting-$id","fixture summary")
            meetingFiles.project(id);check(workspace.readMeeting("meeting-$id")?.summary=="fixture summary")
            val sample=File(root,"purge-fixture.txt").apply{writeText("v05 purge fixture")}
            val deleted=call("file_delete",buildJsonObject{put("path",sample.path)});val token=deleted.content.substringAfter("undo_token=")
            check(host.files.trashEntries().any{it.token==token})
            val retainedTool = host.decorate(host.definitions().first { it.name == "trash_purge" })
            val retainedArgs = buildJsonObject { put("undo_token",token) }.toString()
            checkNotNull(retainedTool.approvalSummary).invoke(retainedArgs)
            val retained = retainedTool.executor.execute(retainedArgs)
            check(retained.isError)
            call("trash_purge_now",buildJsonObject{put("undo_token",token);put("confirm_permanent",true)})
            check(host.files.trashEntries().none{it.token==token})
            check(runCatching{host.files.restoreToken(token)}.isFailure)
            // Reconcile existing recordings too. Only counts leave the device as evidence.
            val legacyIds=meetingFiles.ids().filter{it!=id && meetingFiles.hasSpeech(it)}
            val legacyReadable=legacyIds.count{sessionId->workspace.readMeeting(sessionId)!=null || meetingFiles.meta(sessionId)["workspaceHidden"]?.jsonPrimitive?.booleanOrNull==true}
            check(legacyReadable==legacyIds.size){"仍有录音会议不可读取"}
            val result=buildJsonObject{put("package",context.packageName);put("version",dev.aiharness.BuildConfig.VERSION_NAME);put("meeting_read_ids_title_rename",true);put("meeting_summary_preserved",true);put("legacy_meaningful_recordings",legacyIds.size);put("legacy_readable",legacyReadable);put("scale_index",scale);put("chinese_search",true);put("sensitive_auto_local_cases",sensitiveCases.size);put("sensitive_explicit_cloud_level",3);put("immediate_purge_fixture_only",true);put("empty_trash_isolated_fixture_only",true);put("changed_route_upload_blocked",true);put("local_only",true)}.toString()
            File(context.filesDir,"v05-acceptance.json").writeText(result)
            android.util.Log.i("AIH-FRAMEWORK-V05",result)
            return result
        }finally{
            host.route=oldRoute
            if(recordingCreated){db.withTransaction {
                db.meetingDao().byId("meeting-$id")?.let{db.meetingDao().delete(it)}
                db.documentDao().byId("meeting-$id")?.let{db.documentDao().delete(it)}
                db.sessionDao().byId(id)?.let{db.sessionDao().delete(it)}
            };meetingFiles.dir(id).deleteRecursively()}
            check(root.canonicalFile.parentFile==File(context.filesDir,"agent-files").canonicalFile && root.name=="v05-$id")
            root.listFiles().orEmpty().forEach{it.deleteRecursively()}
            index.build(host.fs,root,parser) // removes vanished fixture rows without indexing other user directories
            root.delete()
        }
    }
    suspend fun pdfOcr():String {
        val file=File(context.cacheDir,"ocr-acceptance-${java.util.UUID.randomUUID()}.pdf")
        val pdf=android.graphics.pdf.PdfDocument()
        try{
            val page=pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(600,200,1).create())
            val bitmap=android.graphics.Bitmap.createBitmap(600,200,android.graphics.Bitmap.Config.ARGB_8888)
            try{
                bitmap.eraseColor(android.graphics.Color.WHITE)
                val paint=android.graphics.Paint().apply{color=android.graphics.Color.BLACK;textSize=36f;isAntiAlias=true}
                android.graphics.Canvas(bitmap).drawText("LOCAL OCR ACCEPTANCE 2026",20f,100f,paint)
                page.canvas.drawBitmap(bitmap,0f,0f,null);pdf.finishPage(page);file.outputStream().use{pdf.writeTo(it)}
            }finally{bitmap.recycle()}
        }finally{pdf.close()}
        val text=try{parser.ocr(file)}finally{file.delete()}
        check(text.contains("2026")){"OCR未识别验收文字：$text"}
        val result="本地扫描PDF OCR通过（未上传）：\n$text"
        File(context.filesDir,"pdf-ocr-acceptance.txt").writeText(result);return result
    }
    suspend fun run():String {
        val base=File(context.filesDir,"agent-files/acceptance-${java.util.UUID.randomUUID()}");check(base.mkdirs())
        try{
        val inbox=File(base,"inbox").apply{mkdir()}
        File(inbox,"meeting.txt").writeText("本地归档验收：测试文件。\n")
        File(inbox,"receipt.csv").writeText("date,amount\n2026-11-15,12.5\n")
        File(inbox,"images").mkdir();File(inbox,"images/sample.bin").writeBytes(ByteArray(4096){(it%251).toByte()})
        fun hashes()=inbox.walkTopDown().filter{it.isFile}.associate{it.relativeTo(inbox).path to FileOperations.hash(it)}
        val before=hashes();val fs=SafeFileSystem(File(context.filesDir,"agent-files"));val archive=DirectoryArchive(fs)
        val args=buildJsonObject{put("path",inbox.path);put("destination",File(base,"organized").path)}.toString()
        val plan=archive.definitions.first{it.name=="archive_plan"}.executor.execute(args);audit.record("archive_plan",args,plan.content);check(!plan.isError){plan.content}
        val token=plan.content.substringAfter("plan_id=").substringBefore('\n');val applyArgs=buildJsonObject{put("plan_id",token)}.toString()
        val applied=archive.definitions.first{it.name=="archive_apply"}.executor.execute(applyArgs);audit.record("archive_apply",applyArgs,applied.content);check(!applied.isError){applied.content}
        check(hashes().isEmpty()){"归档后源文件未全部移走"}
        val undone=DirectoryArchive(fs).undo(token);audit.record("archive_undo",buildJsonObject{put("undo_token",token)}.toString(),undone.content);check(!undone.isError){undone.content}
        val after=hashes();check(before==after){"撤销后哈希不一致"}
        val result=buildJsonObject{put("time",System.currentTimeMillis());put("fixture",base.path);put("files",before.size);put("hashes_match",true);put("undo_after_recreation",true);put("storage",Json.parseToJsonElement(diagnostics.report()))}.toString()
        File(context.filesDir,"framework-acceptance.json").writeText(result);return result
        }finally{LegacyFixtureCleanup.removeOwnedFixture(File(context.filesDir,"agent-files"),base,"acceptance-")}
    }
}
