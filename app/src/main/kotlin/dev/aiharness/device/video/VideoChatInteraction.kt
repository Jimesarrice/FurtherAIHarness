package dev.aiharness.device.video

import dev.aiharness.agent.ToolExecutionContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

data class VideoChatRequest(
    val id:String,val sessionId:String,val type:String,val title:String,val body:String,
    val positive:String="确认",val project:VideoProject?=null,val sentence:String="",
    internal val answer:CompletableDeferred<JsonObject> = CompletableDeferred(),
)

/** Native controls appear above the current chat; model arguments cannot press them. */
@Singleton
class VideoChatInteraction @Inject constructor(){
    private val gate=Mutex()
    private val current=MutableStateFlow<VideoChatRequest?>(null);val request=current.asStateFlow()
    @Volatile var uiAttached:Boolean=false
    private suspend fun open(value:VideoChatRequest):JsonObject{
        check(uiAttached){"CHAT_UI_REQUIRED：请保持应用对话页可见后重试；没有自动确认或启动麦克风"}
        check(gate.tryLock()){"另一个对话内视频操作正在等待用户，请先完成或取消"}
        return try{current.value=value;withTimeout(12*60*1000L){value.answer.await()}}
        finally{if(current.value?.id==value.id)current.value=null;gate.unlock()}
    }
    suspend fun confirm(context:ToolExecutionContext,type:String,title:String,body:String,positive:String):Boolean{
        require(context.sessionId.isNotBlank() && context.turnId.isNotBlank()){"CHAT_CONTEXT_REQUIRED"}
        return open(VideoChatRequest(UUID.randomUUID().toString(),context.sessionId,type,title,body,positive)).text("action")=="approve"
    }
    suspend fun media(context:ToolExecutionContext,type:String,project:VideoProject,sentence:String):JsonObject{
        require(context.sessionId.isNotBlank() && context.turnId.isNotBlank()){"CHAT_CONTEXT_REQUIRED"}
        require(type in setOf("record","import"));val row=project.sentences.single{it.id==sentence}
        return open(VideoChatRequest(UUID.randomUUID().toString(),context.sessionId,type,
            if(type=="record")"为视频逐句录音" else "导入逐句配音",row.text,project=project,sentence=sentence))
    }
    fun respond(id:String,value:JsonObject){current.value?.takeIf{it.id==id}?.answer?.complete(value)}
    fun cancel(id:String)=respond(id,buildJsonObject{put("status","CANCELLED_BY_USER");put("action","cancel");put("message","用户取消，未启动新的配音或导入任务")})
}
