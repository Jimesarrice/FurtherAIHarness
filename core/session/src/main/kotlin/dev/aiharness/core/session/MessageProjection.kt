package dev.aiharness.core.session

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.ToolCallRef

/** Projects append-only events into the visible branch, including content provenance. */
object MessageProjection {
    data class ProjectedMessage(
        val seq: Long?,
        val message: ChatMessage,
        val changes: ChangePreview = ChangePreview.Empty,
    )

    fun deriveMessages(events: List<LoggedEvent>): List<ChatMessage> =
        deriveEntries(events).map { it.message }

    /** Keep source indices, call IDs and pairing, but never reuse the host-only tool payload. */
    fun redactTaskListHistory(messages: List<ChatMessage>, pairMissing: Boolean = false): List<ChatMessage> {
        var reserved = emptySet<String>()
        val redacted = messages.map { message ->
            if (message.role != Role.TOOL) {
                reserved = message.toolCalls.filter { it.name == TASK_LIST_TOOL_NAME }.mapTo(hashSetOf()) { it.id }
            }
            when {
                message.role == Role.TOOL && message.toolCallId in reserved -> message.copy(
                    content = TASK_LIST_HISTORY_RECEIPT, imagePaths = emptyList(), media = emptyList(),
                )
                message.role == Role.ASSISTANT && reserved.isNotEmpty() -> message.copy(
                    toolCalls = message.toolCalls.map { if (it.name == TASK_LIST_TOOL_NAME) it.copy(argumentsJson = "{}") else it },
                )
                else -> message
            }
        }
        if (!pairMissing) return redacted
        return buildList {
            val unanswered = linkedMapOf<String, Set<LocalContentSource>>()
            fun flush() {
                for ((id, sources) in unanswered) add(ChatMessage(Role.TOOL, TASK_LIST_HISTORY_RECEIPT,
                    toolCallId = id, toolResultIsError = true, localSources = sources))
                unanswered.clear()
            }
            for (message in redacted) {
                if (message.role == Role.TOOL) unanswered.remove(message.toolCallId) else flush()
                add(message)
                for (call in message.toolCalls) if (call.name == TASK_LIST_TOOL_NAME) unanswered[call.id] = message.localSources
            }
            flush()
        }
    }

    internal const val TASK_LIST_HISTORY_RECEIPT = "TASK_LIST_HISTORY"

    /** Keep this format stable: it is also the exact-match test for legacy fallback summaries. */
    fun deterministicSummary(messages: List<ChatMessage>): String = messages.takeLast(30).joinToString("\n") {
        "${it.role.name}: ${it.content.take(400)}"
    }.take(6000).ifBlank { "(no earlier context)" }

    fun deriveEntries(events: List<LoggedEvent>): List<ProjectedMessage> = project(events).modelEntries()

    /** Display the full current branch. Context compaction only limits what goes to the model. */
    fun deriveTranscript(events: List<LoggedEvent>): Transcript = project(events).transcript

    data class Transcript(val entries: List<ProjectedMessage>, val compactionSummary: String?)

    private class Projection(
        val transcript: Transcript,
        val summaryEntry: ProjectedMessage?,
        val maskThroughSeq: Long,
    ) {
        fun modelEntries(): List<ProjectedMessage> {
            val summary = summaryEntry ?: return transcript.entries
            return listOf(summary) + transcript.entries.filter { (it.seq ?: Long.MAX_VALUE) > maskThroughSeq }
        }
    }

    private fun project(events: List<LoggedEvent>): Projection {
        val messages = ArrayList<ProjectedMessage>()
        val calls = mutableMapOf<String, ToolCallRef>()
        var compaction: SessionEvent.CompactionSummary? = null
        var rawCompactionSummary: String? = null
        var compactionSeq: Long? = null
        // Older logs did not retain provenance on generated replies. Track inferred sources
        // conservatively, including for summaries that mask the original result.
        var legacySources = emptySet<LocalContentSource>()
        for (le in events) {
            when (val e = le.event) {
                is SessionEvent.UserMessage -> messages.add(
                    ProjectedMessage(le.seq, ChatMessage(Role.USER, e.content, imagePaths = e.imagePaths,
                        media = e.media, localSources = e.localSources + LocalContentSource.attachments(e.imagePaths, e.media) +
                            if ("\n[附件] " in e.content) setOf(LocalContentSource.DOCUMENT) else emptySet()))
                )
                is SessionEvent.AssistantStep -> {
                    e.toolCalls.forEach { calls[it.id] = it }
                    if (e.toolCalls.any { it.name in dev.aiharness.core.engine.TodoToolNames.all }) legacySources += LocalContentSource.TODO
                    messages.add(ProjectedMessage(le.seq, ChatMessage(Role.ASSISTANT, e.text,
                        toolCalls = e.toolCalls, reasoning = e.reasoning, displayParts = e.displayParts,
                        localSources = e.localSources + legacySources)))
                }
                is SessionEvent.ToolResult -> {
                    val inferred = if (e.localSources.isEmpty() && !e.isError) {
                        calls[e.callId]?.let { call ->
                            if (call.name == "file_search" && LocalContentSource.isRecordingReference(e.content)) {
                                setOf(LocalContentSource.RECORDING)
                            } else {
                                LocalContentSource.forTool(call.name, call.argumentsJson)
                            }
                        }.orEmpty()
                    } else emptySet()
                    legacySources += inferred
                    messages.add(ProjectedMessage(le.seq, ChatMessage(Role.TOOL, e.content, toolCallId = e.callId,
                        toolResultIsError = e.isError, media = e.media, localSources = e.localSources + inferred), changes = e.changes))
                }
                is SessionEvent.HistoryRewind -> {
                    messages.removeAll { it.seq != null && it.seq >= e.fromSeq }
                    if (compactionSeq?.let { it >= e.fromSeq } == true) {
                        compaction = null
                        rawCompactionSummary = null
                        compactionSeq = null
                    }
                }
                is SessionEvent.CompactionSummary -> {
                    // Legacy deterministic fallback is identifiable from its exact structured input.
                    // Arbitrary old model prose is not; don't guess which words are task-list data.
                    val covered = messages.filter { (it.seq ?: Long.MAX_VALUE) <= e.maskThroughSeq &&
                        (it.seq ?: Long.MAX_VALUE) > (compaction?.maskThroughSeq ?: Long.MIN_VALUE) }
                        .map { it.message }
                    val rawPrefix = listOfNotNull(rawCompactionSummary?.let { ChatMessage(Role.USER, "[对话摘要]\n$it") })
                    compaction = if (e.summary == deterministicSummary(rawPrefix + covered)) {
                        val prefix = listOfNotNull(compaction?.let { ChatMessage(Role.USER, "[对话摘要]\n${it.summary}") })
                        e.copy(summary = deterministicSummary(redactTaskListHistory(prefix + covered)))
                    } else e
                    rawCompactionSummary = e.summary
                    compactionSeq = le.seq
                }
                else -> Unit
            }
        }
        val safe = messages.zip(redactTaskListHistory(messages.map { it.message })) { entry, redacted ->
            if (entry.message == redacted) entry else entry.copy(message = redacted, changes = ChangePreview.Empty)
        }
        val c = compaction ?: return Projection(Transcript(safe, null), null, 0L)
        val sources = c.localSources + safe.filter { (it.seq ?: Long.MAX_VALUE) <= c.maskThroughSeq }
            .flatMap { it.message.localSources }
        val summary = ProjectedMessage(null, ChatMessage(Role.USER, "[对话摘要]\n${c.summary}", localSources = sources))
        return Projection(Transcript(safe, c.summary), summary, c.maskThroughSeq)
    }
}
