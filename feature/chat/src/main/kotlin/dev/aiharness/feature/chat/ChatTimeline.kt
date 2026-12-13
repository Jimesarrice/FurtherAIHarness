package dev.aiharness.feature.chat

import dev.aiharness.agent.AgentEvent
import dev.aiharness.core.engine.AssistantPartKind
import dev.aiharness.core.engine.ChatMedia
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.session.ChangePreview
import java.io.File
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk

/** Presentation order only; never changes the model request or executes tools. */
sealed interface TimelinePart {
    data class Text(val text:String,val reasoning:Boolean=false,val localSources:Set<dev.aiharness.core.engine.LocalContentSource> = emptySet()):TimelinePart
    data class Tools(val cards:List<ToolCardUi>):TimelinePart
    data class User(val message:ChatMessage):TimelinePart
    data class StageEnd(val text:String):TimelinePart
}

data class LiveTranscript(
    val parts:List<TimelinePart> = emptyList(),
    val committed:List<TimelinePart> = emptyList(),
    private val attemptText:String = "",
    val initialSources: Set<dev.aiharness.core.engine.LocalContentSource> = emptySet(),
){
    fun reduce(event:AgentEvent):LiveTranscript = when(event){
        is AgentEvent.UserInjected -> copy(parts=parts+TimelinePart.User(event.message),committed=parts+TimelinePart.User(event.message),attemptText="")
        AgentEvent.AttemptStarted -> copy(parts=committed,attemptText="")
        AgentEvent.StepCommitted -> {
            val next=if(attemptText.isNotBlank())parts+TimelinePart.StageEnd(attemptText) else parts
            copy(parts=next,committed=next,attemptText="")
        }
        is AgentEvent.ModelChunk -> when(val chunk=event.chunk){
            is StreamChunk.TextDelta -> copy(parts=appendText(parts,chunk.text,false,event.localSources),attemptText=attemptText+chunk.text)
            is StreamChunk.ReasoningDelta -> copy(parts=appendText(parts,chunk.text,true,event.localSources))
            is StreamChunk.ToolCallDelta -> {
                val previous=parts.filterIsInstance<TimelinePart.Tools>().flatMap{it.cards}.lastOrNull{it.streamIndex==chunk.index && it.result==null && (chunk.id.isBlank() || it.callId==chunk.id || it.callId.startsWith("stream-"))}
                val card=ToolCardUi(chunk.id.ifBlank{previous?.callId ?: "stream-${chunk.index}"},chunk.name?.takeIf{it.isNotBlank()} ?: previous?.name.orEmpty(),previous?.argumentsJson.orEmpty()+chunk.argsDelta,streamIndex=chunk.index,localSources=previous?.localSources.orEmpty() + event.localSources)
                copy(parts=upsertCall(parts,card))
            }
            is StreamChunk.BlockEnd -> (chunk.block as? ContentBlock.ToolCall)?.let{call->
                copy(parts=upsertCall(parts,ToolCardUi(call.id,call.name,call.argumentsJson,streamIndex=chunk.index,localSources=event.localSources)))
            }?:this
            else -> this
        }
        is AgentEvent.ToolExecuted -> {
            val citations=if(!event.result.isError)parseCitations(event.result.content) else emptyList()
            val card=ToolCardUi(event.call.id,event.call.name,event.call.argumentsJson,event.result.content,event.result.isError,citations,media=event.result.media,localSources=event.result.localSources,changes=event.result.changes)
            copy(parts=withResult(parts,card),committed=withResult(committed,card))
        }
        else -> this
    }
    /** Freeze the exact visible stage before any asynchronous event-store read. */
    fun messages():List<ChatMessage>{
        val output=mutableListOf<ChatMessage>()
        val text=StringBuilder();val reasoning=StringBuilder()
        val display=mutableListOf<dev.aiharness.core.engine.AssistantDisplayPart>()
        val carriedSources = initialSources.toMutableSet()
        val textSources = linkedSetOf<dev.aiharness.core.engine.LocalContentSource>()
        fun flush(calls:List<dev.aiharness.core.engine.ToolCallRef> = emptyList()){
            if(text.isNotEmpty() || reasoning.isNotEmpty() || calls.isNotEmpty())output+=ChatMessage(Role.ASSISTANT,text.toString(),reasoning=reasoning.toString(),toolCalls=calls,displayParts=display.toList(),localSources=carriedSources + textSources)
            text.clear();reasoning.clear();display.clear();textSources.clear()
        }
        for(part in parts)when(part){
            is TimelinePart.Text->{textSources += part.localSources;if(part.reasoning)reasoning.append(part.text)else text.append(part.text);display+=dev.aiharness.core.engine.AssistantDisplayPart(if(part.reasoning)AssistantPartKind.REASONING else AssistantPartKind.TEXT,part.text.length)}
            is TimelinePart.User->{flush();output+=part.message;carriedSources += part.message.localSources}
            is TimelinePart.StageEnd -> flush()
            is TimelinePart.Tools->{
                val calls=part.cards.map{card->dev.aiharness.core.engine.ToolCallRef(card.callId,card.name.ifBlank{"unfinished_tool"},runCatching{kotlinx.serialization.json.Json.parseToJsonElement(card.argumentsJson);card.argumentsJson}.getOrDefault("{}"))}
                calls.forEach{display+=dev.aiharness.core.engine.AssistantDisplayPart(AssistantPartKind.TOOL,callId=it.id)}
                part.cards.forEach { card ->
                    textSources += card.localSources
                    if (card.name in dev.aiharness.core.engine.TodoToolNames.all) textSources += dev.aiharness.core.engine.LocalContentSource.TODO
                }
                flush(calls)
                part.cards.forEach { card ->
                    carriedSources += card.localSources
                    output += ChatMessage(Role.TOOL, card.result ?: "分支创建于该工具结果提交之前；未在分支中重新执行。",
                        toolCallId = card.callId, toolResultIsError = card.result == null || card.isError,
                        media = card.media, localSources = card.localSources)
                }
            }
        }
        flush();return output
    }
    companion object {
        private fun appendText(parts:List<TimelinePart>,text:String,reasoning:Boolean,sources:Set<dev.aiharness.core.engine.LocalContentSource>):List<TimelinePart>{
            if(text.isEmpty())return parts
            val last=parts.lastOrNull()
            return if(last is TimelinePart.Text && last.reasoning==reasoning)parts.dropLast(1)+last.copy(text=last.text+text,localSources=last.localSources+sources)
            else parts+TimelinePart.Text(text,reasoning,sources)
        }
        internal fun appendTools(parts:List<TimelinePart>,cards:List<ToolCardUi>):List<TimelinePart>{
            val last=parts.lastOrNull()
            if(last is TimelinePart.Text && last.text.isBlank())return appendTools(parts.dropLast(1),cards)
            return if(last is TimelinePart.Tools)parts.dropLast(1)+last.copy(cards=last.cards+cards) else parts+TimelinePart.Tools(cards)
        }
        private fun upsertCall(parts:List<TimelinePart>,card:ToolCardUi):List<TimelinePart>{
            var found=false
            val updated=parts.map{part->if(part is TimelinePart.Tools)part.copy(cards=part.cards.map{old->
                if(old.result==null && (old.callId==card.callId || old.streamIndex==card.streamIndex && card.streamIndex!=null && old.callId.startsWith("stream-"))){found=true;card}else old
            })else part}
            return if(found)updated else appendTools(parts,listOf(card))
        }
        private fun withResult(parts:List<TimelinePart>,card:ToolCardUi):List<TimelinePart>{
            val exists=parts.filterIsInstance<TimelinePart.Tools>().any{group->group.cards.any{it.callId==card.callId}}
            return if(exists)parts.map{part->if(part is TimelinePart.Tools)part.copy(cards=part.cards.map{if(it.callId==card.callId)card else it}) else part}
            else appendTools(parts,listOf(card))
        }
    }
}

sealed interface HistoryTimelineRow {
    data class Message(val messageIndex:Int,val message:ChatMessage,val showActions:Boolean=true):HistoryTimelineRow
    data class Tools(val cards:List<ToolCardUi>):HistoryTimelineRow
}

private fun toolMedia(name:String,result:ChatMessage):List<ChatMedia> {
    if(result.toolResultIsError || result.media.isNotEmpty())return result.media
    if(result.content.length>96_000)return emptyList()
    val paths=when(name){
        "view_image" -> listOfNotNull(Regex("""(?m)^!\[[^\r\n]*]\((file:[^\r\n]+)\)$""").find(result.content)?.groupValues?.get(1)?.let{
            runCatching{File(URI(it)).path}.getOrNull()
        })
        "media_download", "video_task", "video_review", "svg_render" -> {
            val record=runCatching{Json.parseToJsonElement(result.content) as? JsonObject}.getOrNull() ?: return emptyList()
            fun string(key:String)=(record[key] as? JsonPrimitive)?.contentOrNull
            when(name){
                "media_download", "video_review" -> listOfNotNull(string("path"))
                "video_task" -> if(string("status")=="SUCCEEDED" && string("operation") in setOf("RENDERING_VIDEO","RENDERING_FRAMES"))
                    (record["files"] as? JsonArray).orEmpty().mapNotNull{(it as? JsonPrimitive)?.contentOrNull} else emptyList()
                else -> (record["files"] as? JsonArray).orEmpty().mapNotNull{(it as? JsonPrimitive)?.contentOrNull}.filterNot{it.endsWith(".svg",true)}
            }
        }
        else -> emptyList()
    }
    return paths.distinct().take(24).mapNotNull{path->
        if(path.length>4096 || !File(path).isAbsolute)return@mapNotNull null
        val mime=ChatMedia.mimeForName(path) ?: return@mapNotNull null
        ChatMedia(path,mime,sessionOwned=name=="media_download")
    }
}

/** Filter presentation only; frozen history still needs every original call and result. */
internal fun visibleTimelineTools(cards: List<ToolCardUi>): List<ToolCardUi> =
    cards.filterNot { it.name == dev.aiharness.core.session.TASK_LIST_TOOL_NAME }

internal fun visibleHistoryRows(rows: List<HistoryTimelineRow>): List<HistoryTimelineRow> = rows.mapNotNull { row ->
    when (row) {
        is HistoryTimelineRow.Message -> row
        is HistoryTimelineRow.Tools -> visibleTimelineTools(row.cards).takeIf { it.isNotEmpty() }?.let { row.copy(cards = it) }
    }
}

/** Preserve raw stage indices for live reply actions and keep the frozen transcript unmodified. */
internal fun visibleLiveParts(parts: List<TimelinePart>): List<IndexedValue<TimelinePart>> = parts.mapIndexedNotNull { index, part ->
    val visible = when (part) {
        is TimelinePart.Tools -> visibleTimelineTools(part.cards).takeIf { it.isNotEmpty() }?.let { part.copy(cards = it) }
        is TimelinePart.Text -> part.takeIf { it.text.isNotBlank() }
        is TimelinePart.StageEnd -> part.takeIf { it.text.isNotBlank() }
        is TimelinePart.User -> part
    }
    visible?.let { IndexedValue(index, it) }
}

/** Group adjacent calls at their original position; keep edit/regenerate indices from source history. */
fun historyTimeline(messages: List<ChatMessage>, changesByMessageIndex: Map<Int, ChangePreview> = emptyMap()): List<HistoryTimelineRow> {
    val rows=mutableListOf<HistoryTimelineRow>();var consumed=emptySet<String>()
    fun appendTools(cards:List<ToolCardUi>){
        if(cards.isEmpty())return
        val last=rows.lastOrNull()
        if(last is HistoryTimelineRow.Tools)rows[rows.lastIndex]=last.copy(cards=last.cards+cards) else rows+=HistoryTimelineRow.Tools(cards)
    }
    messages.forEachIndexed{index,message->
        if(message.role==Role.TOOL && message.toolCallId in consumed)return@forEachIndexed
        if(message.role!=Role.TOOL)consumed=emptySet()
        if(message.role!=Role.ASSISTANT){rows+=HistoryTimelineRow.Message(index,message);return@forEachIndexed}
        val results=mutableMapOf<String?,Int>();var next=index+1
        while(next<messages.size && messages[next].role==Role.TOOL){results[messages[next].toolCallId]=next;next++}
        fun card(id:String):ToolCardUi? {
            val call=message.toolCalls.firstOrNull{it.id==id}?:return null
            val resultIndex=results[id]
            val result=resultIndex?.let(messages::get)
            return ToolCardUi(call.id,call.name,call.argumentsJson,result?.content,result?.toolResultIsError?:false,result?.let{parseCitations(it.content)}.orEmpty(),media=result?.let{toolMedia(call.name,it)}.orEmpty(),localSources=message.localSources + result?.localSources.orEmpty(),changes=resultIndex?.let(changesByMessageIndex::get) ?: ChangePreview.Empty)
        }
        val parts=message.displayParts
        val ordered=parts.isNotEmpty() && parts.all{it.length>=0} &&
            parts.filter{it.kind==AssistantPartKind.TEXT}.sumOf{it.length.toLong()}==message.content.length.toLong() &&
            parts.filter{it.kind==AssistantPartKind.REASONING}.sumOf{it.length.toLong()}==message.reasoning.length.toLong() &&
            parts.filter{it.kind==AssistantPartKind.TOOL}.map{it.callId}==message.toolCalls.map{it.id}
        if(ordered){
            val firstRow=rows.size;var textOffset=0;var reasoningOffset=0
            if (message.imagePaths.isNotEmpty() || message.media.isNotEmpty()) {
                rows += HistoryTimelineRow.Message(index, message.copy(content = "", reasoning = "", toolCalls = emptyList(), displayParts = emptyList()), false)
            }
            parts.forEach{part->when(part.kind){
                AssistantPartKind.TOOL -> card(part.callId)?.let{appendTools(listOf(it))}
                else -> {
                    val thinking=part.kind==AssistantPartKind.REASONING
                    val content=if(thinking)message.reasoning.substring(reasoningOffset,reasoningOffset+part.length) else message.content.substring(textOffset,textOffset+part.length)
                    if(thinking)reasoningOffset+=part.length else textOffset+=part.length
                    if (content.isNotBlank()) {
                        rows += HistoryTimelineRow.Message(index, message.copy(
                            content = if (thinking) "" else content,
                            reasoning = if (thinking) content else "",
                            toolCalls = emptyList(), imagePaths = emptyList(), displayParts = emptyList(), media = emptyList(),
                        ), false)
                    }
                }
            }}
            val actionRow=(firstRow until rows.size).lastOrNull{(rows[it] as? HistoryTimelineRow.Message)?.message?.content?.isNotBlank()==true}
            if(actionRow!=null)rows[actionRow]=(rows[actionRow] as HistoryTimelineRow.Message).copy(showActions=true)
        }else{
            // Legacy or inconsistent optional presentation metadata must never hide source text.
            if(message.content.isNotBlank() || message.reasoning.isNotBlank() || message.imagePaths.isNotEmpty() || message.toolCalls.isEmpty())rows+=HistoryTimelineRow.Message(index,message.copy(toolCalls=emptyList()))
            appendTools(message.toolCalls.mapNotNull{card(it.id)})
        }
        consumed=message.toolCalls.map{it.id}.toSet()
    }
    return rows
}

/** Freeze only rows already shown through the chosen stage, including intra-step text/tool order. */
internal fun freezeHistoryStage(rows:List<HistoryTimelineRow>):List<ChatMessage>{
    val parts=rows.flatMap{row->when(row){
        is HistoryTimelineRow.Tools->listOf(TimelinePart.Tools(row.cards))
        is HistoryTimelineRow.Message->if(row.message.role!=Role.ASSISTANT)listOf(TimelinePart.User(row.message))else buildList{
            if(row.message.reasoning.isNotEmpty())add(TimelinePart.Text(row.message.reasoning,true,row.message.localSources))
            if(row.message.content.isNotEmpty())add(TimelinePart.Text(row.message.content,localSources=row.message.localSources))
        }
    }}
    return LiveTranscript(parts=parts).messages()
}
