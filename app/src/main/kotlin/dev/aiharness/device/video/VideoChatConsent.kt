package dev.aiharness.device.video

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.ToolExecutionContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.*

/** A chat reply grants only the exact draft/output previously offered in that session. */
@Singleton
class VideoChatConsent @Inject constructor(
    @ApplicationContext context:Context,private val store:VideoProjectStore,private val interaction:VideoChatInteraction,
){
    private val pending=context.getSharedPreferences("video-chat-consent",0)
    private fun key(context:ToolExecutionContext,kind:String)="${context.sessionId}|$kind"
    private fun scriptBinding(p:VideoProject)="${p.id}:${p.revision}:${p.scriptDigest}"
    private fun offer(context:ToolExecutionContext,kind:String,binding:String){
        if(context.sessionId.isBlank() || context.turnId.isBlank())return
        val key=key(context,kind)
        val old=runCatching{Json.parseToJsonElement(pending.getString(key,"")!!).jsonObject}.getOrNull()
        val now=System.currentTimeMillis()
        // A routine re-read before confirming must not replace a previously offered turn.
        if(old?.text("binding")==binding && now-old.number("createdAt") in 0..86_400_000)return
        check(pending.edit().putString(key,buildJsonObject{put("binding",binding);put("turn",context.turnId);put("createdAt",now)}.toString()).commit())
    }
    internal fun recognizes(text:String,kind:String):Boolean{
        val value=text.trim().lowercase()
        if(value.isBlank() || Regex("[?？]|如何|怎么|是否|能否|能不能|如果|假如|等我|待我|修改|改文案|改脚本|重写|调整文案|不要.{0,8}(确认|合成|删除|清理|重试)|别.{0,6}(确认|删除|清理|重试)|暂不|取消|拒绝|don't|do not|\\bnot\\b|\\bif\\b").containsMatchIn(value))return false
        if(kind!="keep" && Regex("不.{0,3}(确认|同意|配音|合成|删除|清理|重试)").containsMatchIn(value))return false
        return when(kind){
            "script"->Regex("^(我已阅读[，,。\\s]*)?(我)?(确认|同意|批准|通过)|^(这版|这个|以上|当前)(文案|脚本)?.{0,6}(可以|没问题|通过)|^(文案|脚本).{0,4}(确认|没问题|通过|可以)|^(请)?(开始配音|生成配音|合成配音)|^按这版|^就用这版|^(可以|好的|好|ok|yes|confirmed|approve)[。！!,.，\\s]*$").containsMatchIn(value)
            "delete"->Regex("(删除|清理).{0,12}(中间|临时)|^(确认删除|确认清理)[。！!,.，\\s]*$").containsMatchIn(value)
            "keep"->Regex("保留|留下|不删|不清理|keep").containsMatchIn(value)
            "retry"->Regex("重试|重新配音|重新合成|再合成|重新生成配音|retry|regenerate").containsMatchIn(value)
            else->false
        }
    }
    private suspend fun authorize(context:ToolExecutionContext,kind:String,binding:String,title:String,body:String,positive:String,allowDialog:Boolean,previousPromptMatches:Boolean=true){
        require(context.sessionId.isNotBlank() && context.turnId.isNotBlank()){"CHAT_CONTEXT_REQUIRED：确认需要真实对话上下文，不能使用模型自报的user_confirmed参数"}
        val value=runCatching{Json.parseToJsonElement(pending.getString(key(context,kind),"")!!).jsonObject}.getOrNull()
        val matching=value?.text("binding")==binding && value.text("turn")!=context.turnId && System.currentTimeMillis()-value.number("createdAt") in 0..86_400_000
        if(matching && previousPromptMatches && recognizes(context.userText,kind))return
        check(allowDialog){"USER_CONFIRMATION_REQUIRED：请在本对话展示这版内容并等待用户明确回复，或启用对话内确认卡片"}
        check(interaction.confirm(context,kind,title,body,positive)){"USER_DECLINED：用户没有确认，未执行操作"}
    }
    private fun consume(context:ToolExecutionContext,kind:String){pending.edit().remove(key(context,kind)).commit()}
    suspend fun observe(name:String,args:JsonObject,result:JsonElement,context:ToolExecutionContext):JsonElement{
        if(context.sessionId.isBlank() || name !in setOf("video_project","video_script_write","video_script_review","video_task","video_cleanup_preview"))return result
        val value=result as? JsonObject?:return result
        if(name=="video_task" && value.text("status")=="RUNNING")return result
        val id=when(name){"video_script_write"->value.text("id");"video_task"->value.text("project");else->args.text("project")}
        if(id.isBlank())return result
        val additions=store.use(id){
            val p=project()
            buildJsonObject{
                if(!p.confirmed && p.sentences.isNotEmpty()){
                    offer(context,"script",scriptBinding(p))
                    put("script_confirmation",buildJsonObject{put("project",id);put("revision",p.revision);put("script_digest",p.scriptDigest);put("script",p.script);put("question","请阅读这版文案；在本对话回复“文案确认，开始配音”即可继续，也可使用对话内确认卡片。")})
                }
                if(p.cleanupPending && p.output.isNotBlank()){
                    val digest=cleanupDigest();offer(context,"delete","$id:$digest");offer(context,"keep","$id:$digest")
                    put("cleanup_confirmation",buildJsonObject{put("project",id);put("cleanup_digest",digest);put("output",p.output);put("files",JsonArray(intermediates().map{JsonPrimitive(it.relativeTo(directory).invariantSeparatorsPath)}));put("question","是否删除生成的中间产物？回复“清理中间文件”或“保留全部”；未选择时保留。")})
                }
                val unknown=load().getValue("sentences").jsonArray.firstOrNull{it.jsonObject.text("state")=="SYNTHESIS_UNKNOWN"}?.jsonObject
                if(unknown!=null){
                    val binding="${scriptBinding(p)}:${unknown.text("id")}:${unknown.text("audio")}:${unknown.text("state")}"
                    offer(context,"retry",binding)
                    put("retry_confirmation",buildJsonObject{put("sentence",unknown.text("id"));put("revision",p.revision);put("script_digest",p.scriptDigest);put("question","上次合成回执未知，可能已经计费。用户明确要求重试后，调用video_narrate_retry。")})
                }
            }
        }
        return JsonObject(value+additions)
    }
    private fun normalize(text:String)=text.replace(Regex("\\s+"),"")
    suspend fun confirmScript(args:JsonObject,context:ToolExecutionContext):VideoProject{
        val p=store.get(args.text("project"));require(p.revision==args.number("revision").toInt() && p.scriptDigest==args.text("script_digest")){"SCRIPT_CHANGED：请重新读取、展示并确认文案"}
        if(p.confirmed)return p
        authorize(context,"script",scriptBinding(p),"确认视频文案 · ${p.title}","版本 ${p.revision}\n\n${p.script}\n\n确认仅适用于这版文案；修改后需重新确认。","确认这版文案",args["allow_dialog"]?.jsonPrimitive?.booleanOrNull!=false,
            p.sentences.all{normalize(context.previousAssistantText).contains(normalize(it.text))})
        val confirmed=store.confirmFromUi(p.id,p.revision,p.scriptDigest);consume(context,"script");return confirmed
    }
    suspend fun cleanup(args:JsonObject,context:ToolExecutionContext):VideoProject{
        val id=args.text("project");val decision=args.text("decision");require(decision in setOf("keep","delete"))
        val snapshot=store.use(id){val p=project();check(p.cleanupPending && p.output.isNotBlank()){"没有等待确认的成片清理"};Triple(p,cleanupDigest(),intermediates().sumOf{it.length()})}
        require(snapshot.second==args.text("cleanup_digest")){"CLEANUP_CHANGED：请重新读取清理清单并确认"}
        authorize(context,decision,"$id:${snapshot.second}","成片后的中间产物 · ${snapshot.first.title}",
            "成片：${snapshot.first.output}\n中间产物：${snapshot.third/1024} KiB\n\n${if(decision=="delete")"删除生成的中间产物。" else "保留所有文件。"}源码、文案、原始配音、完整音轨与成片始终保留。",
            if(decision=="delete")"删除中间产物" else "保留全部",args["allow_dialog"]?.jsonPrimitive?.booleanOrNull!=false,
            context.previousAssistantText.contains(snapshot.first.title) && Regex("清理|中间|保留").containsMatchIn(context.previousAssistantText))
        val p=store.cleanupFromUi(id,decision=="delete",snapshot.second);consume(context,"delete");consume(context,"keep");return p
    }
    suspend fun retry(args:JsonObject,context:ToolExecutionContext,studio:VideoStudio):VideoJob{
        val id=args.text("project");val sentence=args.text("sentence")
        val snapshot=store.use(id){val p=project();requireConfirmed();require(p.revision==args.number("revision").toInt() && p.scriptDigest==args.text("script_digest")){"SCRIPT_CHANGED"};p to load().getValue("sentences").jsonArray.single{it.jsonObject.text("id")==sentence}.jsonObject}
        val p=snapshot.first;val row=snapshot.second;val binding="${scriptBinding(p)}:$sentence:${row.text("audio")}:${row.text("state")}"
        authorize(context,"retry",binding,"重新生成配音 · ${p.title}","$sentence · ${row.text("text")}\n\n这会重新调用当前语音服务，云端可能再次计费。原始音频保留。","确认重新配音",args["allow_dialog"]?.jsonPrimitive?.booleanOrNull!=false)
        val job=studio.retryFromUi(id,sentence,p.revision,p.scriptDigest,row.text("audio"),row.text("state"));consume(context,"retry");return job
    }
}
