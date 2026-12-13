package dev.aiharness.feature.chat

import dev.aiharness.agent.AgentEvent
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.*
import org.junit.Test
import kotlin.test.*

class ChatTimelineTest {
 private fun text(s:String)=AgentEvent.ModelChunk(StreamChunk.TextDelta(0,s))
 private fun thought(s:String)=AgentEvent.ModelChunk(StreamChunk.ReasoningDelta(0,s))
 private fun call(id:String)=AgentEvent.ModelChunk(StreamChunk.BlockEnd(1,ContentBlock.ToolCall(id,"file_stat","{}")))
 private fun done(id:String)=AgentEvent.ToolExecuted(ToolCallRef(id,"file_stat","{}"),ToolResult("exists=true"))
 @Test fun liveOfficePreviewIsDisplayedButNeverBecomesAToolMessage(){
  val call = ToolCallRef("office-1", "office_replace", "{}")
  val changes = dev.aiharness.core.session.ChangePreview.Builder().apply {
   add("第 1 段", "合成私有原文", "合成私有新文")
  }.build()
  val result = ToolResult("已替换 1 处", changes = changes)
  val transcript = LiveTranscript().reduce(AgentEvent.ToolExecuted(call, result)).reduce(AgentEvent.AttemptStarted)
  val card = transcript.parts.filterIsInstance<TimelinePart.Tools>().single().cards.single()
  assertEquals(changes, card.changes)
  assertEquals(listOf(ChatMessage(Role.TOOL, result.content, toolCallId = call.id)), transcript.messages().filter { it.role == Role.TOOL })
 }

 @Test fun reloadAttachesOfficePreviewToTheCorrectToolWithoutChangingModelHistory(){
  val call = ToolCallRef("office-1", "office_replace", "{}")
  val changes = dev.aiharness.core.session.ChangePreview.Builder().apply {
   add("第 1 段", "合成私有原文", "合成私有新文")
  }.build()
  val result = dev.aiharness.core.session.SessionEvent.ToolResult(call.id, "已替换 1 处", changes = changes)
  val events = listOf(dev.aiharness.core.session.SessionEvent.AssistantStep("", toolCalls = listOf(call)), result)
   .mapIndexed { index, event -> dev.aiharness.core.session.LoggedEvent(index + 1L, 0L, "s", event) }
  val projection = dev.aiharness.core.session.MessageProjection
  val entries = projection.deriveEntries(events)
  val messages = projection.deriveMessages(events)
  val rows = historyTimeline(messages, mapOf(1 to entries[1].changes))
  val card = rows.filterIsInstance<HistoryTimelineRow.Tools>().single().cards.single()
  assertEquals(changes, card.changes)
  val expected = ChatMessage(Role.TOOL, result.content, toolCallId = call.id)
  assertEquals(expected, messages.last())
  assertEquals(expected, freezeHistoryStage(rows).last())
 }

 @Test fun taskListHidingDoesNotChangeMixedBatchOrderIndicesOrForkInputs() {
  val reserved = dev.aiharness.core.session.TASK_LIST_TOOL_NAME
  val steps = listOf(ToolCallRef("one", "file_stat", "{}"), ToolCallRef("plan", reserved, "{}"), ToolCallRef("two", "file_list", "{}"))
  var live = LiveTranscript().reduce(text("before"))
  for (step in steps) live = live.reduce(AgentEvent.ModelChunk(StreamChunk.BlockEnd(1, ContentBlock.ToolCall(step.id, step.name, step.argumentsJson))))
  live = live.reduce(AgentEvent.StepCommitted)
  for (step in steps) live = live.reduce(AgentEvent.ToolExecuted(step, ToolResult("result-${step.id}")))
  val group = live.parts.filterIsInstance<TimelinePart.Tools>().single().cards
  assertEquals(steps.map { it.id }, group.map { it.callId })
  assertEquals(listOf("one", "two"), visibleTimelineTools(group).map { it.callId })
  assertTrue(visibleTimelineTools(group.filter { it.name == reserved }).isEmpty())
  val messages = listOf(ChatMessage(Role.USER, "first")) + live.messages() + ChatMessage(Role.USER, "next")
  val rows = historyTimeline(messages)
  val restored = rows.filterIsInstance<HistoryTimelineRow.Tools>().single().cards
  assertEquals(listOf("one", "two"), visibleTimelineTools(restored).map { it.callId })
  assertEquals(listOf(0, 1, messages.lastIndex), rows.filterIsInstance<HistoryTimelineRow.Message>().map { it.messageIndex })
  val frozen = freezeHistoryStage(rows)
  assertEquals(steps, frozen.flatMap { it.toolCalls })
  assertEquals(steps.map { it.id }, frozen.filter { it.role == Role.TOOL }.map { it.toolCallId })
 }

 @Test fun pureTaskListRowsDoNotOccupySpaceOrShiftRawStageActions() {
  val reserved = dev.aiharness.core.session.TASK_LIST_TOOL_NAME
  val plan = ToolCallRef("plan", reserved, "{\"fixture\":true}")
  val messages = listOf(ChatMessage(Role.USER, "first"), ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(plan)),
   ChatMessage(Role.TOOL, "fixture receipt", toolCallId = plan.id), ChatMessage(Role.USER, "next"))
  val rawRows = historyTimeline(messages)
  assertEquals(3, rawRows.size)
  assertEquals(listOf(0, 3), visibleHistoryRows(rawRows).map { (it as HistoryTimelineRow.Message).messageIndex })
  val part = TimelinePart.Tools(listOf(ToolCardUi(plan.id, plan.name, plan.argumentsJson)))
  assertTrue(visibleLiveParts(listOf(part, TimelinePart.Text(" "))).isEmpty())
  val raw = listOf(part, TimelinePart.Text("reply"), TimelinePart.StageEnd("reply"))
  assertEquals(listOf(1, 2), visibleLiveParts(raw).map { it.index })
  assertEquals(plan, LiveTranscript(parts = raw).messages().first().toolCalls.single())
 }

 @Test fun incompleteTodoCallRetainsProvenanceInLiveBranch(){
  val todo = setOf(LocalContentSource.TODO)
  val transcript = LiveTranscript(initialSources = setOf(LocalContentSource.MAIL))
   .reduce(text("前言"))
   .reduce(AgentEvent.ModelChunk(StreamChunk.BlockEnd(1, ContentBlock.ToolCall("todo-1", TodoToolNames.CREATE, """{"title":"fixture"}""")), todo))
   .reduce(AgentEvent.ModelChunk(StreamChunk.TextDelta(2, "后文"), todo))
   .reduce(AgentEvent.StepCommitted)
  val messages = transcript.copy(parts = transcript.committed).messages()
  val call = messages.single { it.toolCalls.isNotEmpty() }
  assertEquals(setOf(LocalContentSource.MAIL, LocalContentSource.TODO), call.localSources)
  assertTrue(call.toolCalls.single().argumentsJson.contains("fixture"))
  assertTrue(LocalContentSource.TODO in messages.last().localSources)
 }
 @Test fun intermediateOutputSurvivesNextAttemptAndToolsRemainAtTheirOriginalPosition(){
  var t=LiveTranscript().reduce(AgentEvent.AttemptStarted).reduce(thought("先检查")).reduce(text("先看文件")).reduce(call("a")).reduce(call("b")).reduce(AgentEvent.StepCommitted)
  val first=t.parts.filterIsInstance<TimelinePart.Tools>().single();assertEquals(listOf("a","b"),first.cards.map{it.callId});assertTrue(first.cards.all{it.result==null})
  t=t.reduce(done("b")).reduce(done("a")).reduce(AgentEvent.AttemptStarted).reduce(thought("继续核对")).reduce(text("中间结论")).reduce(call("c")).reduce(AgentEvent.StepCommitted)
  assertEquals(listOf("reasoning","text","tools","reasoning","text","tools"),t.parts.filterNot{it is TimelinePart.StageEnd}.map{if(it is TimelinePart.Text)if(it.reasoning)"reasoning" else "text" else "tools"})
  assertEquals("中间结论",t.parts.filterIsInstance<TimelinePart.StageEnd>().last().text);assertEquals(listOf("a","b"),(t.parts[2] as TimelinePart.Tools).cards.map{it.callId})
  t=t.reduce(done("c")).reduce(AgentEvent.AttemptStarted).reduce(text("最终答案"));assertEquals(9,t.parts.size);assertTrue((t.parts[2] as TimelinePart.Tools).cards.all{it.result!=null})
 }
 @Test fun retryDropsOnlyUncommittedAttemptIncludingToolsMergedIntoPreviousGroup(){
  var t=LiveTranscript().reduce(call("a")).reduce(AgentEvent.StepCommitted).reduce(done("a")).reduce(AgentEvent.AttemptStarted)
  t=t.reduce(call("failed")).reduce(text("失败请求的部分输出")).reduce(AgentEvent.AttemptStarted)
  assertEquals(1,t.parts.size);assertEquals(listOf("a"),(t.parts.single() as TimelinePart.Tools).cards.map{it.callId});assertNotNull((t.parts.single() as TimelinePart.Tools).cards.single().result)
  t=t.reduce(call("retry")).reduce(AgentEvent.StepCommitted);assertEquals(listOf("a","retry"),(t.parts.single() as TimelinePart.Tools).cards.map{it.callId})
 }
 @Test fun thoughtAndTextInterleavingNeverMovesToolCardsBelowLaterOutput(){
  val t=LiveTranscript().reduce(text("A")).reduce(call("a")).reduce(thought("B")).reduce(call("b")).reduce(text("C"))
  assertEquals(5,t.parts.size);assertEquals("A",(t.parts[0] as TimelinePart.Text).text);assertEquals("B",(t.parts[2] as TimelinePart.Text).text);assertEquals("C",(t.parts[4] as TimelinePart.Text).text)
 }
 @Test fun historyGroupsOnlyAdjacentCallsAndPreservesSourceIndicesAndErrorFlags(){
  val a=ToolCallRef("a","file_stat","{}");val b=ToolCallRef("b","file_stat","{}");val c=ToolCallRef("c","file_list","{}")
  val messages=listOf(ChatMessage(Role.USER,"问题"),ChatMessage(Role.ASSISTANT,"前言",toolCalls=listOf(a)),ChatMessage(Role.TOOL,"not found",toolCallId="a",toolResultIsError=true),ChatMessage(Role.ASSISTANT,"",toolCalls=listOf(b)),ChatMessage(Role.TOOL,"ok",toolCallId="b"),ChatMessage(Role.ASSISTANT,"中间结论",reasoning="可见思考",toolCalls=listOf(c)),ChatMessage(Role.TOOL,"ok",toolCallId="c"),ChatMessage(Role.ASSISTANT,"最终结论"))
  val rows=historyTimeline(messages);assertEquals(6,rows.size);assertEquals(listOf(0,1,5,7),rows.filterIsInstance<HistoryTimelineRow.Message>().map{it.messageIndex})
  val groups=rows.filterIsInstance<HistoryTimelineRow.Tools>();assertEquals(listOf(2,1),groups.map{it.cards.size});assertTrue(groups.first().cards.first().isError);assertEquals("not found",groups.first().cards.first().result)
  assertEquals("可见思考",(rows[3] as HistoryTimelineRow.Message).message.reasoning)
 }
 @Test fun whitespaceBetweenCallsDoesNotCreateSeparateGroups(){
  val t=LiveTranscript().reduce(call("a")).reduce(text("\n\n")).reduce(call("b")).reduce(thought("  ")).reduce(call("c"))
  assertEquals(1,t.parts.size);assertEquals(listOf("a","b","c"),(t.parts.single() as TimelinePart.Tools).cards.map{it.callId})
 }
 @Test fun orphanResultsAndUserBoundariesAreNotHidden(){
  val rows=historyTimeline(listOf(ChatMessage(Role.TOOL,"orphan",toolCallId="unknown"),ChatMessage(Role.USER,"next"),ChatMessage(Role.TOOL,"after user",toolCallId="unknown")))
  assertEquals(3,rows.size);assertTrue(rows.all{it is HistoryTimelineRow.Message})
 }
 @Test fun withinOneModelStepHistoryKeepsTextThoughtAndToolInterleaving(){
  val display=listOf(AssistantDisplayPart(AssistantPartKind.TEXT,2),AssistantDisplayPart(AssistantPartKind.TOOL,callId="a"),AssistantDisplayPart(AssistantPartKind.REASONING,2),AssistantDisplayPart(AssistantPartKind.TEXT,2),AssistantDisplayPart(AssistantPartKind.TOOL,callId="b"))
  val step=ChatMessage(Role.ASSISTANT,"前言结论",reasoning="思考",toolCalls=listOf(ToolCallRef("a","file_stat","{}"),ToolCallRef("b","file_list","{}")),displayParts=display)
  val rows=historyTimeline(listOf(step,ChatMessage(Role.TOOL,"ok",toolCallId="a"),ChatMessage(Role.TOOL,"ok",toolCallId="b")))
  assertEquals(5,rows.size);assertEquals("前言",(rows[0] as HistoryTimelineRow.Message).message.content);assertEquals("a",(rows[1] as HistoryTimelineRow.Tools).cards.single().callId)
  assertEquals("思考",(rows[2] as HistoryTimelineRow.Message).message.reasoning);assertEquals("结论",(rows[3] as HistoryTimelineRow.Message).message.content);assertEquals("b",(rows[4] as HistoryTimelineRow.Tools).cards.single().callId)
  assertEquals(listOf(0,0,0),rows.filterIsInstance<HistoryTimelineRow.Message>().map{it.messageIndex});assertEquals(listOf(false,false,true),rows.filterIsInstance<HistoryTimelineRow.Message>().map{it.showActions})
 }
 @Test fun invalidOptionalPresentationMetadataFallsBackWithoutHidingText(){
  val source=ChatMessage(Role.ASSISTANT,"完整正文",displayParts=listOf(AssistantDisplayPart(AssistantPartKind.TEXT,999)))
  val rows=historyTimeline(listOf(source));assertEquals("完整正文",(rows.single() as HistoryTimelineRow.Message).message.content)
 }

 @Test fun forkStageBeforeToolExcludesLaterTextAndAfterToolPreservesItsResult(){
  val call=ToolCallRef("a","doc_read","{}")
  val source=listOf(ChatMessage(Role.USER,"question"),ChatMessage(Role.ASSISTANT,"beforeafter",toolCalls=listOf(call),displayParts=listOf(AssistantDisplayPart(AssistantPartKind.TEXT,6),AssistantDisplayPart(AssistantPartKind.TOOL,callId="a"),AssistantDisplayPart(AssistantPartKind.TEXT,5))),ChatMessage(Role.TOOL,"result",toolCallId="a"))
  val rows=historyTimeline(source)
  val before=freezeHistoryStage(rows.take(2))
  assertEquals(listOf("question","before"),before.map{it.content});assertTrue(before.last().toolCalls.isEmpty())
  val after=freezeHistoryStage(rows.take(3))
  assertEquals(listOf("question","before","result"),after.map{it.content});assertFalse(after.last().toolResultIsError)
  assertFalse(after.any{it.content.contains("after")})
 }
 @Test fun toolStartsOnFirstDeltaAndDistinctCallsNeverShareArguments(){
  val first=AgentEvent.ModelChunk(StreamChunk.ToolCallDelta(0,"a","doc_read","{\"id\":"))
  var t=LiveTranscript().reduce(first)
  assertNull((t.parts.single() as TimelinePart.Tools).cards.single().result)
  t=t.reduce(AgentEvent.ModelChunk(StreamChunk.ToolCallDelta(0,"b","doc_read","{}")))
  val cards=(t.parts.single() as TimelinePart.Tools).cards
  assertEquals(2,cards.size);assertEquals("{}",cards.last().argumentsJson)
 }
 @Test fun legacyPreviewUsesKnownToolReceiptsAndNeverAssistantClaims(){
   val view=ToolCallRef("view","view_image","{}")
   val download=ToolCallRef("download","media_download","{}")
   val picture=java.io.File("a b.png").absoluteFile
   val movie=kotlinx.serialization.json.JsonPrimitive(java.io.File("clip.mp4").absolutePath)
   val rows=historyTimeline(listOf(
       ChatMessage(Role.ASSISTANT,"",toolCalls=listOf(view,download)),
       ChatMessage(Role.TOOL,"width=80\n![preview](${picture.toURI()})",toolCallId="view"),
       ChatMessage(Role.TOOL,"""{"path":$movie}""",toolCallId="download"),
       ChatMessage(Role.ASSISTANT,"![fabricated](file:/fake/a.png)"),
   ))
   val previews=rows.filterIsInstance<HistoryTimelineRow.Tools>().single().cards.flatMap{it.media}
   assertEquals(listOf("image/png","video/mp4"),previews.map{it.mimeType})
   assertEquals(picture.path,previews.first().path);assertTrue(previews.last().sessionOwned)
   assertTrue(rows.filterIsInstance<HistoryTimelineRow.Message>().single().message.media.isEmpty())
  }
  @Test fun frozenLiveStagePreservesCompleteReasoningAndPairsEveryToolWithoutExecution(){
  val thought="思考".repeat(16000)
  val t=LiveTranscript().reduce(thought(thought)).reduce(text("前言")).reduce(call("pending")).reduce(AgentEvent.UserInjected(ChatMessage(Role.USER,"插话"))).reduce(text("后续"))
  val messages=t.messages()
  assertEquals(thought,messages.first().reasoning)
  assertEquals(listOf(Role.ASSISTANT,Role.TOOL,Role.USER,Role.ASSISTANT),messages.map{it.role})
  assertTrue(messages[1].toolResultIsError);assertEquals("pending",messages[1].toolCallId)
  assertEquals("后续",messages.last().content)
  val changed=t.reduce(done("pending"))
  assertNotEquals(messages[1].content,changed.messages()[1].content)
  assertTrue(messages[1].toolResultIsError)
 }
}
