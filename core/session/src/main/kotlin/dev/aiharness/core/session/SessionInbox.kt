package dev.aiharness.core.session

/** Durable user inbox. Insertion is acceptance, never an execution receipt. */
data class PendingInput(val id:String,val text:String,val imagePaths:List<String> = emptyList(),val nextStep:Boolean=false,val media:List<dev.aiharness.core.engine.ChatMedia> = emptyList(),val localSources:Set<dev.aiharness.core.engine.LocalContentSource> = emptySet(), val attachmentPaths:List<String> = emptyList())

object SessionInbox {
    fun derive(events:List<LoggedEvent>):List<PendingInput> {
        val pending=linkedMapOf<String,PendingInput>()
        for(row in events)when(val event=row.event){
            is SessionEvent.InboxPut -> pending[event.input.id]=event.input
            is SessionEvent.InboxRemove -> pending.remove(event.id)
            is SessionEvent.UserMessage -> if(event.inboxId.isNotBlank())pending.remove(event.inboxId)
            else -> Unit
        }
        return pending.values.toList()
    }
}

/** Forks copy a frozen visible prefix; never execute copied calls or leave orphan tool IDs. */
object SessionFork {
    fun conversation(events:List<LoggedEvent>,throughMessage:Int):List<SessionEvent>{
        return fromMessages(MessageProjection.deriveMessages(events),throughMessage)
    }
    fun fromMessages(messages:List<dev.aiharness.core.engine.ChatMessage>,throughMessage:Int):List<SessionEvent>{
        require(throughMessage in messages.indices){"FORK_STAGE_INVALID"}
        val prefix=MessageProjection.redactTaskListHistory(messages.take(throughMessage+1))
        val output=mutableListOf<SessionEvent>()
        prefix.forEachIndexed{index,message->when(message.role){
            dev.aiharness.core.engine.Role.USER -> output+=SessionEvent.UserMessage(message.content,message.imagePaths,media=message.media,localSources=message.localSources)
            dev.aiharness.core.engine.Role.ASSISTANT -> {
                output+=SessionEvent.AssistantStep(message.content,message.reasoning,message.toolCalls,message.displayParts,message.localSources)
                message.toolCalls.forEach{call->
                    val result=prefix.asSequence().drop(index+1).takeWhile{it.role==dev.aiharness.core.engine.Role.TOOL}.firstOrNull{it.toolCallId==call.id}
                    val fallback = if (call.name == TASK_LIST_TOOL_NAME) MessageProjection.TASK_LIST_HISTORY_RECEIPT
                        else "分支创建于该工具结果提交之前；未在分支中重新执行。"
                    output+=SessionEvent.ToolResult(call.id,result?.content ?: fallback,result?.toolResultIsError ?: true,result?.media.orEmpty(),result?.localSources.orEmpty())
                }
            }
            else -> Unit
        }}
        return output
    }
}
