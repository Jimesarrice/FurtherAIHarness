package dev.aiharness.core.data.session

import dev.aiharness.core.engine.ToolCallRef
import dev.aiharness.core.engine.AssistantDisplayPart
import dev.aiharness.core.engine.AssistantPartKind
import dev.aiharness.core.engine.ChatMedia
import dev.aiharness.core.session.ChangePreview
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.session.TaskListItem
import dev.aiharness.core.session.TaskListSnapshot
import dev.aiharness.core.session.TaskItemStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 事件落库的稳定类型名（写入 `events.type`；改名等于破坏既有数据）。 */
object SessionEventTypes {
    const val USER_MESSAGE = "user/message"
    const val HISTORY_REWIND = "history/rewind"
    const val ASSISTANT_STEP = "assistant/step"
    const val TOOL_RESULT = "tool/result"
    const val TOOL_APPROVAL = "tool/approval"
    const val MODEL_SELECTION = "model/selection"
    const val COMPACTION_SUMMARY = "compaction/summary"
    const val LLM_RETRY = "llm/retry"
    const val TURN_START = "turn/start"
    const val TURN_END = "turn/end"
    const val INFERENCE_MEASURED = "inference/measured"
}

/**
 * SessionEvent ↔ (type, payloadJson) 编解码。
 *
 * 手工 JsonObject 而非序列化注解：事件是 append-only 的历史格式，
 * 必须容忍未来新增字段；未知 type 在读取时返回 null 由调用方跳过，
 * 这样旧版本 App 打开新版本数据库不会因一条事件整段投影失败。
 */
object SessionEventCodec {

    data class Encoded(val type: String, val payloadJson: String)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun encode(event: SessionEvent): Encoded = when (event) {
        is SessionEvent.UserMessage -> Encoded(
            SessionEventTypes.USER_MESSAGE,
            buildJsonObject {
                put("content", event.content)
                putSources(event.localSources)
                if(event.inboxId.isNotBlank())put("inboxId",event.inboxId)
                if (event.imagePaths.isNotEmpty()) {
                    put("imagePaths", buildJsonArray { event.imagePaths.forEach { add(it) } })
                }
                if(event.media.isNotEmpty()) put("media", encodeMedia(event.media))
                if (event.attachmentPaths.isNotEmpty()) put("attachmentPaths", buildJsonArray { event.attachmentPaths.forEach { add(it) } })
            }.toString(),
        )

        is SessionEvent.InboxPut -> Encoded("inbox/put",buildJsonObject{val i=event.input;put("id",i.id);put("text",i.text);put("nextStep",i.nextStep);putSources(i.localSources);put("imagePaths",buildJsonArray{i.imagePaths.forEach{add(it)}});if(i.media.isNotEmpty())put("media",encodeMedia(i.media));if(i.attachmentPaths.isNotEmpty())put("attachmentPaths",buildJsonArray{i.attachmentPaths.forEach{add(it)}})}.toString())
        is SessionEvent.InboxRemove -> Encoded("inbox/remove",buildJsonObject{put("id",event.id)}.toString())
        is SessionEvent.DraftSources -> Encoded("draft/sources", buildJsonObject {
            put("revision", event.revision)
            putSources(event.localSources)
        }.toString())
        is SessionEvent.ForkOrigin -> Encoded("session/fork",buildJsonObject{put("parentSessionId",event.parentSessionId);put("throughMessage",event.throughMessage)}.toString())
        is SessionEvent.HistoryRewind -> Encoded(
            SessionEventTypes.HISTORY_REWIND,
            buildJsonObject { put("fromSeq", event.fromSeq) }.toString(),
        )

        is SessionEvent.AssistantStep -> Encoded(
            SessionEventTypes.ASSISTANT_STEP,
            buildJsonObject {
                put("text", event.text)
                putSources(event.localSources)
                put("reasoning", event.reasoning)
                if (event.nestedTodoWriteCallIds.isNotEmpty()) {
                    put("nestedTodoWriteCallIds", buildJsonArray { event.nestedTodoWriteCallIds.forEach { add(it) } })
                }
                if(event.displayParts.isNotEmpty())put("displayParts",buildJsonArray{event.displayParts.forEach{part->add(buildJsonObject{put("kind",part.kind.name);put("length",part.length);put("callId",part.callId)})}})
                put("toolCalls", buildJsonArray {
                    event.toolCalls.forEach { call ->
                        add(buildJsonObject {
                            put("id", call.id)
                            put("name", call.name)
                            put("argumentsJson", call.argumentsJson)
                        })
                    }
                })
            }.toString(),
        )

        is SessionEvent.ToolResult -> Encoded(
            SessionEventTypes.TOOL_RESULT,
            buildJsonObject {
                put("callId", event.callId)
                put("content", event.content)
                put("isError", event.isError)
                putSources(event.localSources)
                if(event.media.isNotEmpty()) put("media", encodeMedia(event.media))
                if (event.changes.segments.isNotEmpty()) {
                    put("changes", buildJsonArray {
                        event.changes.segments.forEach { segment ->
                            add(buildJsonObject {
                                put("label", segment.label)
                                put("before", segment.before)
                                put("after", segment.after)
                            })
                        }
                    })
                    if (event.changes.total > event.changes.segments.size) put("changeCount", event.changes.total)
                }
                event.taskList?.let { put("taskList", encodeTaskList(it)) }
            }.toString(),
        )

        is SessionEvent.ToolApproval -> Encoded(
            SessionEventTypes.TOOL_APPROVAL,
            buildJsonObject {
                put("callId", event.callId)
                put("toolName", event.toolName)
                put("approved", event.approved)
            }.toString(),
        )

        is SessionEvent.ModelSelection -> Encoded(
            SessionEventTypes.MODEL_SELECTION,
            buildJsonObject { put("model", event.model) }.toString(),
        )

        is SessionEvent.CompactionSummary -> Encoded(
            SessionEventTypes.COMPACTION_SUMMARY,
            buildJsonObject {
                put("summary", event.summary)
                put("maskThroughSeq", event.maskThroughSeq)
                putSources(event.localSources)
            }.toString(),
        )

        is SessionEvent.LlmRetry -> Encoded(
            SessionEventTypes.LLM_RETRY,
            buildJsonObject {
                put("attempt", event.attempt)
                put("delayMs", event.delayMs)
                put("reason", event.reason)
            }.toString(),
        )

        is SessionEvent.InferenceMeasured -> Encoded(SessionEventTypes.INFERENCE_MEASURED,buildJsonObject{
            val m=event.metrics
            put("turnId",m.turnId);put("requestId",m.requestId);put("model",m.model);m.firstTokenMs?.let{put("firstTokenMs",it)};put("elapsedMs",m.elapsedMs);m.generationMs?.let{put("generationMs",it)};put("contextLimit",m.contextLimit);put("estimatedInputTokens",m.estimatedInputTokens);put("failed",m.failed)
            m.usage?.let{u->put("usage",buildJsonObject{put("input",u.inputTokens);put("output",u.outputTokens);put("reasoning",u.reasoningTokens);put("cacheRead",u.cacheReadTokens);put("cacheWrite",u.cacheWriteTokens);put("cacheMetricsAvailable",u.cacheMetricsAvailable)})}
        }.toString())

        is SessionEvent.TaskBudget -> Encoded("task/budget",buildJsonObject{
            with(event.state){
                put("toolRounds",toolRounds);put("toolLimit",toolLimit);put("videoWorkflow",videoWorkflow)
                put("searches",searches);put("searchLimit",searchLimit);put("reads",reads);put("readLimit",readLimit)
                put("contentTokens",contentTokens);put("contentLimit",contentLimit);put("contentBlocked",contentBlocked)
            }
        }.toString())

        is SessionEvent.TurnStart -> Encoded(
            SessionEventTypes.TURN_START,
            buildJsonObject { put("turnId", event.turnId) }.toString(),
        )

        is SessionEvent.TurnEnd -> Encoded(
            SessionEventTypes.TURN_END,
            buildJsonObject {
                put("turnId", event.turnId)
                put("reason", event.reason)
            }.toString(),
        )
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putSources(sources: Set<dev.aiharness.core.engine.LocalContentSource>) {
        if (sources.isNotEmpty()) put("localSources", buildJsonArray { sources.forEach { add(it.name) } })
    }

    private fun decodeSources(payload: JsonObject): Set<dev.aiharness.core.engine.LocalContentSource> =
        payload["localSources"].asArrayOrNull().orEmpty().mapNotNull { value ->
            dev.aiharness.core.engine.LocalContentSource.entries.firstOrNull { it.name == value.stringOrNull() }
        }.toSet()

    private fun encodeMedia(items:List<ChatMedia>)=buildJsonArray {
        items.forEach{ add(buildJsonObject{put("path",it.path);put("mimeType",it.mimeType);put("sessionOwned",it.sessionOwned)}) }
    }

    private fun decodeAttachmentPaths(payload: JsonObject): List<String> =
        payload["attachmentPaths"].asArrayOrNull().orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

    private fun decodeMedia(payload:JsonObject):List<ChatMedia> = payload["media"].asArrayOrNull().orEmpty().mapNotNull {
        val row=it.asObjectOrNull() ?: return@mapNotNull null
        val path=row.stringOr("path")
        val mime=row.stringOr("mimeType")
        if (!java.io.File(path).isAbsolute || path.length>4096 || (!mime.startsWith("image/") && !mime.startsWith("video/") && mime != "application/pdf")) return@mapNotNull null
        ChatMedia(path,mime,row.booleanOr("sessionOwned",false))
    }

    private fun encodeTaskList(snapshot: TaskListSnapshot) = buildJsonObject {
        put("turnId", snapshot.turnId)
        put("version", snapshot.version)
        put("items", buildJsonArray {
            snapshot.items.forEach { item ->
                add(buildJsonObject {
                    put("id", item.id)
                    put("text", item.text)
                    put("status", item.status.name)
                })
            }
        })
    }

    private fun decodeTaskList(payload: JsonObject): TaskListSnapshot? {
        val value = payload["taskList"] as? JsonObject ?: return null
        return runCatching {
            fun JsonObject.strictText(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: error("invalid task list text")
            val version = (value["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                ?: error("invalid task list version")
            val rows = value["items"] as? JsonArray ?: error("missing task items")
            require(rows.size in 1..TaskListSnapshot.MAX_TASK_ITEMS)
            val items = rows.map { element ->
                val row = element as? JsonObject ?: error("invalid task item")
                TaskListItem(
                    id = row.strictText("id"),
                    text = row.strictText("text"),
                    status = TaskItemStatus.valueOf(row.strictText("status")),
                )
            }
            TaskListSnapshot(value.strictText("turnId"), version, items)
        }.getOrNull()
    }

    private fun decodeChanges(payload: JsonObject): ChangePreview {
        val builder = ChangePreview.Builder()
        fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        for (item in payload["changes"].asArrayOrNull().orEmpty()) {
            val row = item.asObjectOrNull() ?: continue
            val label = row.text("label") ?: continue
            val before = row.text("before") ?: continue
            val after = row.text("after") ?: continue
            builder.add(label, before, after)
        }
        return builder.build((payload["changeCount"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull)
    }

    /** 未知 type / 非法 payload → null（调用方跳过，不中断会话投影）。 */
    fun decode(type: String, payloadJson: String): SessionEvent? {
        val payload = runCatching { json.parseToJsonElement(payloadJson).asObjectOrNull() }
            .getOrNull() ?: return null
        return when (type) {
            "inbox/put" -> SessionEvent.InboxPut(dev.aiharness.core.session.PendingInput(payload.stringOr("id"),payload.stringOr("text"),payload["imagePaths"].asArrayOrNull()?.mapNotNull{(it as? JsonPrimitive)?.content}?:emptyList(),payload.booleanOr("nextStep",false),decodeMedia(payload),decodeSources(payload),decodeAttachmentPaths(payload)))
            "inbox/remove" -> SessionEvent.InboxRemove(payload.stringOr("id"))
            "draft/sources" -> SessionEvent.DraftSources(payload.stringOr("revision"), decodeSources(payload))
            "session/fork" -> SessionEvent.ForkOrigin(payload.stringOr("parentSessionId"),payload.intOr("throughMessage"))
            SessionEventTypes.USER_MESSAGE ->
                SessionEvent.UserMessage(
                    content = payload.stringOr("content"),
                    inboxId = payload.stringOr("inboxId"),
                    imagePaths = payload["imagePaths"].asArrayOrNull()
                        ?.mapNotNull { (it as? JsonPrimitive)?.content }
                        ?: emptyList(),
                    media = decodeMedia(payload),
                    localSources = decodeSources(payload),
                    attachmentPaths = decodeAttachmentPaths(payload),
                )

            SessionEventTypes.HISTORY_REWIND -> SessionEvent.HistoryRewind(
                fromSeq = payload.longOr("fromSeq"),
            )

            SessionEventTypes.ASSISTANT_STEP -> SessionEvent.AssistantStep(
                text = payload.stringOr("text"),
                reasoning = payload.stringOr("reasoning"),
                localSources = decodeSources(payload),
                nestedTodoWriteCallIds = payload["nestedTodoWriteCallIds"].asArrayOrNull().orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet(),
                displayParts = payload["displayParts"].asArrayOrNull()?.mapNotNull{element->
                    val item=element.asObjectOrNull()?:return@mapNotNull null
                    val kind=runCatching{AssistantPartKind.valueOf(item.stringOr("kind"))}.getOrNull()?:return@mapNotNull null
                    AssistantDisplayPart(kind,item.intOr("length"),item.stringOr("callId"))
                }?:emptyList(),
                toolCalls = payload["toolCalls"].asArrayOrNull()?.mapNotNull { el ->
                    val o = el.asObjectOrNull() ?: return@mapNotNull null
                    ToolCallRef(
                        id = o.stringOr("id"),
                        name = o.stringOr("name"),
                        argumentsJson = o.stringOr("argumentsJson"),
                    )
                } ?: emptyList(),
            )

            SessionEventTypes.TOOL_RESULT -> SessionEvent.ToolResult(
                callId = payload.stringOr("callId"),
                content = payload.stringOr("content"),
                isError = payload.booleanOr("isError", false),
                media = decodeMedia(payload),
                localSources = decodeSources(payload),
                changes = decodeChanges(payload),
                taskList = decodeTaskList(payload),
            )

            SessionEventTypes.TOOL_APPROVAL -> SessionEvent.ToolApproval(
                callId = payload.stringOr("callId"),
                toolName = payload.stringOr("toolName"),
                approved = payload.booleanOr("approved", false),
            )

            SessionEventTypes.MODEL_SELECTION -> SessionEvent.ModelSelection(payload.stringOr("model"))

            SessionEventTypes.COMPACTION_SUMMARY -> SessionEvent.CompactionSummary(
                summary = payload.stringOr("summary"),
                maskThroughSeq = payload.longOr("maskThroughSeq"),
                localSources = decodeSources(payload),
            )

            SessionEventTypes.LLM_RETRY -> SessionEvent.LlmRetry(
                attempt = payload.intOr("attempt"),
                delayMs = payload.longOr("delayMs"),
                reason = payload.stringOr("reason"),
            )

            SessionEventTypes.INFERENCE_MEASURED -> {
                val u=payload["usage"].asObjectOrNull()
                SessionEvent.InferenceMeasured(dev.aiharness.core.session.InferenceMetrics(
                    turnId=payload.stringOr("turnId"),requestId=payload.stringOr("requestId"),model=payload.stringOr("model"),
                    firstTokenMs=payload["firstTokenMs"].stringOrNull()?.toLongOrNull(),elapsedMs=payload.longOr("elapsedMs"),generationMs=payload["generationMs"].stringOrNull()?.toLongOrNull(),
                    usage=u?.let{dev.aiharness.core.engine.TokenUsage(it.intOr("input"),it.intOr("output"),it.intOr("reasoning"),it.intOr("cacheRead"),it.intOr("cacheWrite"),it.booleanOr("cacheMetricsAvailable",false))},
                    contextLimit=payload.intOr("contextLimit"),estimatedInputTokens=payload.intOr("estimatedInputTokens"),failed=payload.booleanOr("failed",false),
                ))
            }
            "task/budget" -> SessionEvent.TaskBudget(dev.aiharness.core.session.TaskBudgetState(
                toolRounds=payload.intOr("toolRounds").coerceAtLeast(0), toolLimit=payload.intOr("toolLimit").coerceIn(1,96),
                searches=payload.intOr("searches").coerceAtLeast(0), searchLimit=payload.intOr("searchLimit").coerceIn(0,30),
                reads=payload.intOr("reads").coerceAtLeast(0), readLimit=payload.intOr("readLimit").coerceIn(0,50),
                contentTokens=payload.intOr("contentTokens").coerceAtLeast(0), contentLimit=payload.intOr("contentLimit").coerceIn(0,32000),
                contentBlocked=payload.booleanOr("contentBlocked",false), videoWorkflow=payload.booleanOr("videoWorkflow",false),
            ))
            SessionEventTypes.TURN_START -> SessionEvent.TurnStart(payload.stringOr("turnId"))

            SessionEventTypes.TURN_END -> SessionEvent.TurnEnd(
                turnId = payload.stringOr("turnId"),
                reason = payload.stringOr("reason"),
            )

            else -> null
        }
    }

    private fun JsonObject.stringOr(key: String): String = this[key].stringOrNull() ?: ""

    private fun JsonObject.booleanOr(key: String, default: Boolean): Boolean =
        this[key].stringOrNull()?.toBooleanStrictOrNull() ?: default

    private fun JsonObject.longOr(key: String): Long = this[key].stringOrNull()?.toLongOrNull() ?: 0L

    private fun JsonObject.intOr(key: String): Int = this[key].stringOrNull()?.toIntOrNull() ?: 0

    private fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject

    private fun JsonElement?.asArrayOrNull(): JsonArray? = this as? JsonArray

    private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.content
}
