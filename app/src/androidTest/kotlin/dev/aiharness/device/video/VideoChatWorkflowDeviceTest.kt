package dev.aiharness.device.video

import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.agent.*
import dev.aiharness.core.engine.*
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.MessageProjection
import java.io.File
import java.util.ArrayDeque
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.Assert.*

/** Scripted LLM, real AgentLoop/host decorators/tools/local TTS/Project/codec; no cloud calls. */
@RunWith(AndroidJUnit4::class)
class VideoChatWorkflowDeviceTest{
    private data class Step(val name:String,val args:(GenerateRequest)->JsonObject={buildJsonObject{}})
    private class Engine(steps:List<Step>,private val finalText:String):CompletionEngine{
        override val id="video-chat-acceptance";private val queue=ArrayDeque(steps);private var calls=0
        private fun result(request:GenerateRequest)=Json.parseToJsonElement(request.messages.last{it.role==Role.TOOL}.content).jsonObject
        override fun stream(request:GenerateRequest):Flow<StreamChunk> = flow{
            while(queue.peekFirst()?.name=="wait" && result(request).text("status")=="SUCCEEDED")queue.removeFirst()
            if(queue.isEmpty()){
                emit(StreamChunk.BlockStart(0,BlockType.TEXT));emit(StreamChunk.TextDelta(0,finalText));emit(StreamChunk.BlockEnd(0,ContentBlock.Text(finalText)));emit(StreamChunk.Finish(FinishReason.STOP))
            }else{
                val step=queue.peekFirst();val name=if(step.name=="wait")"video_task" else step.name
                val args=if(step.name=="wait"){
                    val previous=result(request);assertEquals(previous.toString(),"RUNNING",previous.text("status"));buildJsonObject{put("id",previous.text("id"));put("wait_seconds",20)}
                }else{queue.removeFirst();step.args(request)}
                val id="chat-call-${++calls}";val raw=args.toString()
                emit(StreamChunk.BlockStart(0,BlockType.TOOL_CALL));emit(StreamChunk.ToolCallDelta(0,id,name,raw));emit(StreamChunk.BlockEnd(0,ContentBlock.ToolCall(id,name,raw)));emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
            }
        }
        override suspend fun stop(){}
    }
    @Test(timeout=300000) fun chatConfirmationToLocalNarrationRenderReviewAndCleanup()=runBlocking{
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val ep=EntryPointAccessors.fromApplication(context.applicationContext,VideoStudioEntryPoint::class.java)
        val studio=ep.studio();val settings=ep.settings();val before=settings.settings.first()
        val events=InMemoryEventStore();val session="video-chat-device-${System.nanoTime()}"
        val registry=ToolRegistry(ep.tools().definitions.map(ep.hostTools()::decorate))
        assertTrue(registry.all().map{it.name}.containsAll(listOf("video_script_confirm","video_voice_settings","video_voice_configure","video_audio_record","video_audio_import","video_narrate_retry","video_sfx_write","video_cleanup")))
        var id="";var revision=0;var digest="";var cleanup=""
        fun project()=buildJsonObject{put("project",id)}
        fun confirm()=buildJsonObject{put("project",id);put("revision",revision);put("script_digest",digest);put("allow_dialog",false)}
        fun jsonResult(request:GenerateRequest)=Json.parseToJsonElement(request.messages.last{it.role==Role.TOOL}.content).jsonObject
        suspend fun turn(text:String,steps:List<Step>,answer:String):List<AgentEvent>{
            val history=MessageProjection.deriveMessages(events.events(session))
            return AgentLoop(Engine(steps,answer),registry,ApprovalGate(mode={ApprovalMode.FULL}),AgentConfig(maxIterations=8,videoMaxIterations=32),events,session)
                .run(GenerateRequest(model="fake",messages=history+ChatMessage(Role.USER,text))).toList()
        }
        try{
            val script="在对话里确认文案，直接完成视频。"
            val first=turn("制作视频，先给我看文案，不要替我确认。",listOf(
                Step("video_project_create"){buildJsonObject{put("title","对话全流程验收");put("request","聊天确认、本地配音、场景、成片和清理")}},
                Step("video_script_write"){r->id=jsonResult(r).text("id");buildJsonObject{put("project",id);put("sentences",JsonArray(listOf(JsonPrimitive(script))))}},
                Step("video_script_confirm"){r->val p=jsonResult(r);revision=p.number("revision").toInt();digest=p.text("scriptDigest");confirm()},
                Step("video_script_review"){r->assertTrue(r.messages.last{it.role==Role.TOOL}.content.contains("USER_CONFIRMATION_REQUIRED"));project()},
            ),"工程：对话全流程验收\n文案版本2：\n$script\n请确认这版文案，再开始配音。")
            assertEquals(1,first.filterIsInstance<AgentEvent.ToolExecuted>().count{it.result.isError})
            assertFalse(studio.store.get(id).confirmed)
            val second=turn("文案确认，开始配音，使用本地Vivian并完成视频。",listOf(
                Step("video_project"){project()},Step("video_script_confirm"){confirm()},
                Step("video_voice_configure"){buildJsonObject{put("backend","qwen3-local");put("local_voice","vivian")}},
                Step("video_narrate"){project()},Step("wait"),
                Step("video_audio_merge"){project()},Step("wait"),
                Step("video_project"){project()},
                Step("video_code_write"){r->assertTrue(jsonResult(r).number("durationUs")>0);buildJsonObject{put("project",id);put("source","async function renderFrame(stage){const{ctx,width,height,time}=stage;ctx.fillStyle='#17428a';ctx.fillRect(0,0,width,height);ctx.fillStyle='#ffffff';ctx.font='bold 64px sans-serif';ctx.fillText('Chat video workflow',100,160);ctx.font='42px sans-serif';ctx.fillText('1080p / 60 fps',100,240);ctx.fillRect(100,320,Math.max(1,800*time/stage.duration),12);}")}},
                Step("video_frames"){buildJsonObject{put("project",id);put("frames",JsonArray(listOf(JsonPrimitive(0))))}},Step("wait"),
                Step("video_render"){project()},Step("wait"),
                Step("video_review"){buildJsonObject{put("project",id);put("times_ms",JsonArray(listOf(JsonPrimitive(0))))}},
                Step("video_cleanup_preview"){project()},
            ),"对话全流程验收：成片已完成并核查。是否清理中间文件？未选择时全部保留。")
            assertTrue(second.filterIsInstance<AgentEvent.ToolExecuted>().filter{it.result.isError}.toString(),second.filterIsInstance<AgentEvent.ToolExecuted>().none{it.result.isError})
            val p=studio.store.get(id);assertTrue(p.confirmed);assertTrue(p.cleanupPending);assertEquals(1920,p.format.width);assertEquals(1080,p.format.height);assertEquals(60,p.format.fps)
            val previews=MessageProjection.deriveMessages(events.events(session)).flatMap{it.media}
            assertTrue(previews.any{it.mimeType=="video/mp4" && File(it.path).isFile && !it.sessionOwned})
            assertTrue(previews.any{it.mimeType=="image/png" && File(it.path).isFile && !it.sessionOwned})
            val metrics=File(context.getExternalFilesDir(null),"v190-acceptance").apply{mkdirs()}
            File(p.path,p.output).copyTo(File(metrics,"chat-studio-demo.mp4"),overwrite=true)
            val image=File(p.path,"frames").listFiles()!!.first{it.extension=="png"};val bitmap=BitmapFactory.decodeFile(image.path)
            assertEquals(1920,bitmap.width);assertEquals(1080,bitmap.height);assertEquals(Color.rgb(23,66,138),bitmap.getPixel(5,5));bitmap.recycle()
            val generated=studio.store.use(id){intermediates().map{it.relativeTo(directory).invariantSeparatorsPath}.also{cleanup=cleanupDigest()}}
            assertTrue(generated.isNotEmpty())
            val last=turn("请清理中间文件。",listOf(Step("video_cleanup"){buildJsonObject{put("project",id);put("decision","delete");put("cleanup_digest",cleanup);put("allow_dialog",false)}}),"已清理中间文件，源码、原配音、完整音轨和成片保留。")
            assertTrue(last.filterIsInstance<AgentEvent.ToolExecuted>().none{it.result.isError})
            studio.store.use(id){generated.forEach{assertFalse(file(it).exists())};assertTrue(file(p.output).isFile);assertTrue(file("code/scene.js").isFile);assertTrue(file(load().text("audioTrack")).isFile);assertTrue(file(load().getValue("sentences").jsonArray[0].jsonObject.text("take")).isFile)}
            File(metrics,"chat-workflow-metrics.txt").writeText("project=$id\nsession=$session\nprojectPath=${p.path}\nscriptedLlmRealAgentLoop=true\nappHostDecorator=true\nsameTurnSelfConfirmationRejectedInFullApprovalMode=true\nuserChatConfirmation=true\nrealLocalTts=true\nwidth=1920\nheight=1080\nfps=60\nframes=${p.format.frames(p.durationUs)}\nrenderAndReview=true\nchatCleanup=true\nprotectedFilesPreserved=true\nworkspacePageRequired=false\ncloudCalls=false\nmicrophoneCaptured=false\n")
        }finally{settings.configureTts(before.ttsBackend,before.qwenTtsVoice,before.ttsVoice,before.ttsModel,before.audioProviderId)}
    }
}
