package dev.aiharness.core.engine

/** Host-side prompt budgeting. The engine still checks the fully rendered token count. */
class BoundedTextBudget(
    val context: Int,
    private val estimateTokens: (String) -> Int = { it.encodeToByteArray().size },
) {
    private val outputReserve = minOf(512, context / 4).coerceAtLeast(1)
    private fun cost(message: ChatMessage): Long = estimateTokens(message.content).toLong() + 24 +
        message.toolCalls.sumOf { estimateTokens(it.name).toLong() + estimateTokens(it.argumentsJson) + 32 }
    fun estimateToolTokens(tools: List<ToolSchema>): Long = if (tools.isEmpty()) 0L else 512L +
        tools.sumOf { estimateTokens(it.name).toLong() + estimateTokens(it.description) + estimateTokens(it.parametersJson) + 32 }

    private fun promptOverhead(tools: List<ToolSchema>): Long = 96L + estimateToolTokens(tools)

    fun outputLimit(messages: List<ChatMessage>, requested: Int, tools: List<ToolSchema> = emptyList()): Int {
        val free = context - promptOverhead(tools) - messages.sumOf(::cost)
        require(free >= outputReserve) { budgetError(tools) }
        val cap = if (tools.isEmpty()) outputReserve else minOf(2048L, free).toInt()
        return if (requested > 0) minOf(requested, cap) else cap
    }

    private fun budgetError(tools: List<ToolSchema>): String =
        "本机模型输入超出 ${context} token 预算，请缩短输入、系统提示词或引用内容。" +
            if (tools.isNotEmpty()) "也可减少本轮启用的工具。" else ""

    /** Preserve system + latest input in full. Fit recent whole plain-text turns; don't rewrite history. */
    fun fit(system: ChatMessage, recent: List<ChatMessage>, latest: ChatMessage): List<ChatMessage> {
        outputLimit(listOf(system, latest), 0)
        var remaining = context - promptOverhead(emptyList()) - outputReserve - cost(system) - cost(latest)
        val turns = mutableListOf<List<ChatMessage>>()
        var user: ChatMessage? = null
        for (message in recent) {
            when (message.role) {
                Role.USER -> user = message.takeIf { it.imagePaths.isEmpty() && it.media.isEmpty() }
                Role.ASSISTANT -> {
                    val input = user
                    if (input != null && message.imagePaths.isEmpty() && message.media.isEmpty() && message.toolCalls.isEmpty()) {
                        turns.add(listOf(input, message))
                    }
                    user = null
                }
                else -> user = null
            }
        }
        val tail = turns.asReversed().takeWhile { turn ->
            remaining -= turn.sumOf(::cost)
            remaining >= 0
        }.asReversed().flatten()
        return tail + latest
    }

    /** Fit the final request, without ever truncating or evicting an unanswered input. */
    fun fitRequired(
        system: ChatMessage,
        history: List<ChatMessage>,
        required: List<ChatMessage>,
        meetingReference: String = "",
        tools: List<ToolSchema> = emptyList(),
        keepToolHistory: Boolean = false,
    ): List<ChatMessage> {
        require(required.all {
            if (it.role == Role.TOOL && keepToolHistory) true
            else (it.role == Role.USER || (it.role == Role.ASSISTANT && keepToolHistory)) &&
                it.imagePaths.isEmpty() && it.media.isEmpty()
        }) {
            "Qwen4 的聊天输入支持文本，不支持直接输入媒体。"
        }
        val allowance = context - promptOverhead(tools) - outputReserve - cost(system)
        val fittedRequired = fitToolResults(required, allowance, tools)
        var remaining = allowance - fittedRequired.sumOf(::cost)
        val reference = fitMeetingReference(meetingReference, (remaining - 2).coerceAtLeast(0).toInt())
        val fittedSystem = if (reference.isEmpty()) system else system.copy(
            content = system.content + "\n\n" + reference,
            localSources = system.localSources + LocalContentSource.RECORDING,
        )
        remaining -= cost(fittedSystem) - cost(system)

        val turns = if (keepToolHistory) completeToolTurns(history) else plainTurns(history)
        val recent = turns.asReversed().takeWhile { turn ->
            remaining -= turn.sumOf(::cost)
            remaining >= 0
        }.asReversed().flatten()
        return listOf(fittedSystem) + recent + fittedRequired
    }

    private fun plainTurns(history: List<ChatMessage>): List<List<ChatMessage>> {
        val turns = mutableListOf<List<ChatMessage>>()
        val inputs = mutableListOf<ChatMessage>()
        for (message in history) {
            val plain = message.imagePaths.isEmpty() && message.media.isEmpty() && message.toolCalls.isEmpty()
            when {
                message.role == Role.USER && plain -> inputs.add(message)
                else -> {
                    if (message.role == Role.ASSISTANT && plain && inputs.isNotEmpty()) turns.add(inputs + message)
                    inputs.clear()
                }
            }
        }
        return turns
    }

    /** Keep assistant calls and their corresponding replies in the same history group. */
    private fun completeToolTurns(history: List<ChatMessage>): List<List<ChatMessage>> = buildList {
        val turn = mutableListOf<ChatMessage>()
        val pending = mutableSetOf<String>()
        for (message in history) {
            when {
                message.role != Role.TOOL && (message.imagePaths.isNotEmpty() || message.media.isNotEmpty()) -> {
                    turn.clear()
                    pending.clear()
                }
                message.role == Role.USER -> {
                    if (pending.isNotEmpty()) {
                        turn.clear()
                        pending.clear()
                    }
                    turn.add(message)
                }
                turn.isEmpty() -> Unit
                message.role == Role.ASSISTANT && pending.isEmpty() -> {
                    turn.add(message)
                    if (message.toolCalls.isEmpty()) {
                        add(turn.toList())
                        turn.clear()
                    } else {
                        pending.addAll(message.toolCalls.map { it.id })
                        if ("" in pending || pending.size != message.toolCalls.size) {
                            turn.clear()
                            pending.clear()
                        }
                    }
                }
                message.role == Role.TOOL && pending.remove(message.toolCallId) -> turn.add(message)
                else -> {
                    turn.clear()
                    pending.clear()
                }
            }
        }
    }

    private fun fitToolResults(required: List<ChatMessage>, allowance: Long, tools: List<ToolSchema>): List<ChatMessage> {
        if (required.sumOf(::cost) <= allowance) return required
        val fixed = required.sumOf { cost(if (it.role == Role.TOOL) it.copy(content = "") else it) }
        require(fixed <= allowance) { budgetError(tools) }
        var left = allowance - fixed
        var results = required.count { it.role == Role.TOOL }
        return required.map { message ->
            if (message.role != Role.TOOL) return@map message
            val share = (left / results--).toInt()
            val content = if (estimateTokens(message.content) <= share) message.content else {
                val notice = "\n[工具结果已截短，完整内容见工具回执]"
                if (share < estimateTokens(notice)) ""
                else utf8Prefix(message.content, share - estimateTokens(notice)) + notice
            }
            left -= estimateTokens(content)
            message.copy(content = content)
        }
    }

    private fun fitMeetingReference(reference: String, available: Int): String {
        if (reference.isBlank() || available <= 0) return ""
        val prefix = utf8Prefix(reference, available)
        val open = "<meeting_transcript>\n"
        val close = "\n</meeting_transcript>"
        val bodyStart = reference.indexOf(open).let { if (it < 0) -1 else it + open.length }
        if (bodyStart < 0) return prefix.takeUnless { it.isBlank() }.orEmpty()
        val bodyEnd = reference.lastIndexOf(close).takeIf { it >= bodyStart } ?: return ""
        if (reference.substring(bodyStart, bodyEnd).isBlank()) return ""
        if (prefix.length == reference.length) return prefix
        val suffix = "\n[引用已截短]$close"
        val shortened = utf8Prefix(reference.substring(0, bodyEnd), available - suffix.encodeToByteArray().size)
        return if (shortened.length > bodyStart && shortened.substring(bodyStart).isNotBlank()) shortened + suffix else ""
    }

    /** A host character-limit cut may already have split a surrogate pair. Never copy half of one. */
    private fun utf8Prefix(text: String, maxBytes: Int): String {
        var index = 0
        var bytes = 0
        while (index < text.length) {
            val ch = text[index]
            val width = when {
                ch.code < 0x80 -> 1
                ch.code < 0x800 -> 2
                ch.isHighSurrogate() && text.getOrNull(index + 1)?.isLowSurrogate() == true -> 4
                ch.isSurrogate() -> break
                else -> 3
            }
            if (bytes + width > maxBytes) break
            bytes += width
            index += if (width == 4) 2 else 1
        }
        return text.substring(0, index)
    }
}
