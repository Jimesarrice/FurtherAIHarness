package dev.aiharness.feature.chat

import dev.aiharness.core.engine.ChatMessage

internal data class ChatToolStatus(
    val awaitingApproval: Int,
    val failed: Int,
    val pending: Int,
    val succeeded: Int,
)

internal fun chatToolStatus(cards: List<ToolCardUi>, approvalCallId: String?): ChatToolStatus {
    val awaitingApproval = cards.count { it.result == null && it.callId == approvalCallId }
    val failed = cards.count { it.result != null && it.isError }
    val running = cards.count { it.result == null }
    return ChatToolStatus(awaitingApproval, failed, running - awaitingApproval, cards.size - running - failed)
}

internal fun activeChatReasoningIndex(running: Boolean, parts: List<IndexedValue<TimelinePart>>): Int? =
    parts.lastOrNull()?.takeIf { running && (it.value as? TimelinePart.Text)?.reasoning == true }?.index

/** Collapsed thinking text can stream without changing the transcript's visible height. */
internal fun chatFollowContent(parts: List<IndexedValue<TimelinePart>>): List<IndexedValue<TimelinePart>> =
    parts.map { (index, part) ->
        val visible = when (part) {
            is TimelinePart.Text -> if (part.reasoning) part.copy(text = "", localSources = emptySet()) else part
            is TimelinePart.Tools -> part.copy(cards = part.cards.map { card ->
                card.copy(argumentsJson = "", result = card.result?.let { "" }, citations = emptyList())
            })
            else -> part
        }
        IndexedValue(index, visible)
    }

internal fun messageImagePaths(message: ChatMessage): Set<String> =
    (message.imagePaths + message.media.filter { it.mimeType.startsWith("image/") }.map { it.path }).toSet()
