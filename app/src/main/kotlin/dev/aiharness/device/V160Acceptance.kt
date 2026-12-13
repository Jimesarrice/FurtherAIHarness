package dev.aiharness.device

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.*
import dev.aiharness.core.engine.*
import dev.aiharness.core.session.*
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

/** Explicitly invoked, isolated local acceptance. Does not authorize Termux or change production quota. */
@Singleton
class V160Acceptance @Inject constructor(@ApplicationContext private val context:Context){
    suspend fun run(host:AndroidHostTools):String {
        val root=File(host.fs.workspace,"v160-${UUID.randomUUID()}").apply{check(mkdirs())}
        val beforeTrash=host.files.trashEmptyFingerprint();val beforeQuota=host.cloudQuota.status();val beforeAccess=host.development.termuxAuthorized
        val meetings=File(host.fs.workspace,"meetings")
        fun metadata()=meetings.walkTopDown().filter{it.isFile}.associate{it.path to (it.length() to it.lastModified())}
        val beforeMeetings=metadata();var prompts=0;var simulatedUploads=0
        try{
            val isolated=SafeFileSystem(root);val files=androidFileOperations(isolated)
            val input=File(root,"input.txt").apply{writeText("acceptance fixture bytes")};val hash=FileOperations.hash(input)
            val output=File(root,"must-not-exist.txt")
            val scripts=ScriptTools(File(root,"scripts"))
            scripts.definitions().first{it.name=="script_register"}.executor.execute("""{"name":"script_acceptance","description":"fixture read","allowed_tools":["file_read","file_write"],"source":"function main(a){var read=tools.call('file_read',{path:a.path});var write=tools.call('file_write',{path:a.destination,content:'should not execute'});return {read:read,denied:write.isError,java:typeof java};}"}""")
            val registry=ToolRegistry((files.definitions+scripts.definitions()).map{t->if(t.name=="file_write")t.copy(approvalLevel={2})else t})
            var requestCount=0
            val engine=object:CompletionEngine{
                override val id="acceptance-local-no-model"
                override fun stream(request:GenerateRequest):Flow<StreamChunk> = flow{
                    if(requestCount++==0){
                        emit(StreamChunk.TextDelta(0,"先调用隔离脚本。"))
                        emit(StreamChunk.BlockEnd(1,ContentBlock.ToolCall("script-parent","script_acceptance",buildJsonObject{put("path",input.path);put("destination",output.path)}.toString())))
                        emit(StreamChunk.Usage(TokenUsage(80,21,0,20,0,true)));emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                    }else{
                        emit(StreamChunk.TextDelta(0,"完成"));emit(StreamChunk.Usage(TokenUsage(100,11,0,0,0,true)));emit(StreamChunk.Finish(FinishReason.STOP))
                    }
                }
                override suspend fun stop(){}
            }
            val store=InMemoryEventStore()
            val events=AgentLoop(engine,registry,ApprovalGate(Approver{_,name,_->check(name=="file_write");prompts++;false},mode={ApprovalMode.AUTOMATIC}),eventStore=store,sessionId="isolated",onDevice=true).run(GenerateRequest("acceptance-simulated",listOf(ChatMessage(Role.USER,"fixture")),contextLimit=4096)).toList()
            val scriptResult=events.filterIsInstance<AgentEvent.ToolExecuted>().single().result
            check(!scriptResult.isError && scriptResult.content.contains("acceptance fixture bytes") && scriptResult.content.contains("undefined") && prompts==1 && !output.exists()){"脚本桥接审批未满足预期：${scriptResult.content}"}
            val reloaded=ScriptTools(File(root,"scripts"));check(reloaded.list().single().name=="script_acceptance")
            val statistics=SessionStatistics.derive(store.events("isolated"));check(statistics.rounds==1 && statistics.requests==2 && statistics.totalTokens==232L && statistics.cacheHitRate==0.1)
            val archive=DirectoryArchive(isolated,VerifiedFileMove{_,_->false})
            val inbox=File(root,"inbox").apply{mkdir()};val cross=File(inbox,"cross.txt").apply{writeText("copy verify undo")};val expected=FileOperations.hash(cross)
            val plan=archive.definitions.first{it.name=="archive_plan"}.executor.execute(buildJsonObject{put("path",inbox.path);put("destination",File(root,"organized").path)}.toString());check(!plan.isError)
            val id=plan.content.substringAfter("plan_id=").substringBefore('\n')
            val applied=archive.definitions.first{it.name=="archive_apply"}.executor.execute(buildJsonObject{put("plan_id",id)}.toString());check(!applied.isError && !cross.exists()){applied.content}
            check(!archive.undo(id).isError && FileOperations.hash(cross)==expected)
            // Actual private->shared filesystem transfer, only within a new owned UUID directory.
            var sharedVerified=false
            if(android.os.Build.VERSION.SDK_INT>=30 && android.os.Environment.isExternalStorageManager()){
                val shared=File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),"aih-v160-${UUID.randomUUID()}")
                check(shared.mkdirs());val target=File(shared,"copy.txt")
                try{val source=File(root,"cross-volume.txt").apply{writeText("cross-volume acceptance")};val expectedHash=FileOperations.hash(source);val modified=source.lastModified();VerifiedFileMove().move(source,target,expectedHash,modified);check(!source.exists() && FileOperations.hash(target)==expectedHash);VerifiedFileMove().move(target,source,expectedHash,modified);check(!target.exists() && FileOperations.hash(source)==expectedHash);sharedVerified=true}
                finally{check(shared.listFiles()?.isEmpty()==true){"自检共享目录存在待核对文件，保留：${shared.path}"};check(shared.delete())}
            }
            val runner=DocumentParseRunner({_,_,pages->check(pages=="2");"selected page 2"},{false},{},{f,_->check(f.readText()=="selected page 2");simulatedUploads++;"simulated response"},root)
            check(!runner.run(input,"cloud","local_only",false,"2","fixture").isError && simulatedUploads==1)
            val local=runner.run(input,"auto","local_only",false,"2","fixture");check(!local.isError && simulatedUploads==1)
            val launch=host.decorate(host.definitions().first{it.name=="app_launch"}).executor.execute(buildJsonObject{put("package",context.packageName)}.toString());check(!launch.isError){launch.content}
            check(FileOperations.hash(input)==hash && beforeQuota==host.cloudQuota.status() && beforeAccess==host.development.termuxAuthorized && beforeTrash==host.files.trashEmptyFingerprint() && beforeMeetings==metadata())
            val result=buildJsonObject{
                put("version",dev.aiharness.BuildConfig.VERSION_NAME);put("package",context.packageName);put("script_rhino_executed",true);put("script_persist_reload",true);put("nested_write_denied_before_execution",true);put("nested_approval_prompts",prompts);put("java_namespace_unavailable",true)
                put("archive_forced_fallback_and_undo",true);put("archive_private_shared_roundtrip",sharedVerified);put("selected_cloud_only_extracted_text",true);put("auto_local_policy_success",true);put("self_app_launch",true)
                put("statistics_requests",statistics.requests);put("statistics_rounds",statistics.rounds);put("statistics_tokens",statistics.totalTokens);put("statistics_cache_hit_rate",statistics.cacheHitRate!!);put("statistics_source","controlled model chunks; real AgentLoop and telemetry projection")
                put("termux_installed",host.termux.installed());put("termux_authorization_unchanged",true);put("termux_real_commands",0);put("network_requests",0);put("simulated_uploads",simulatedUploads);put("production_quota_unchanged",true);put("existing_trash_unchanged",true);put("existing_meeting_files_unchanged",beforeMeetings.size)
            }.toString()
            File(context.filesDir,"v160-acceptance.json").writeText(result);return result
        }finally{LegacyFixtureCleanup.removeOwnedFixture(host.fs.workspace,root,"v160-")}
    }
}
