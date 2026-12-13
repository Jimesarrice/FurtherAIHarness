package dev.aiharness.engine.local

import dev.aiharness.core.engine.BlockType
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.TokenUsage
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 端侧工具调用组装器：模型输出一个或多个
 * `<tool_call>{"name":...,"arguments":{...}}</tool_call>` 时，逐个转成统一
 * [StreamChunk.ToolCallDelta]/[ContentBlock.ToolCall]；其余文本照常流式输出。
 *
 * 协议由 [LocalPromptBuilder.toolGuide] 注入。一次回复里可以连续输出多个调用，
 * 由 AgentLoop 统一执行并回喂；因此不再在首个调用处提前取消生成，等模型自然结束。
 */
class LocalToolCallAssembler(
    private val callIdPrefix: String = "local_tool_call",
    tools: List<ToolSchema> = emptyList(),
    private val malformedSink: MalformedCallSink? = null,
) : LocalStreamAssembler {

    private val schemas = tools.associateBy { it.name }
    private val hasPlainDocWriteSchema by lazy {
        val schema = schemas["doc_write"]
        val properties = ToolArguments.objectOrNull(schema?.parametersJson)?.get("properties") as? JsonObject
        listOf("title", "content").all { (properties?.get(it) as? JsonObject)?.get("type") == JsonPrimitive("string") }
    }
    private val pending = StringBuilder()
    private val think = ThinkTagSplitter()
    private val visible = StringBuilder()
    private val calls = ArrayList<ContentBlock.ToolCall>()
    private val leadingWhitespace = StringBuilder()
    private var thinkCarry = ""
    private var hasReasoning = false
    private var bareJsonPossible = schemas.isNotEmpty()

    private var started = false
    private var finished = false
    private var capturing = false
    private var scanFrom = 0
    private var format: CallFormat? = null
    private var quoted = false
    private var escaped = false
    private var inParameter = false
    private var captureInterrupted = false
    private var captureHasRejectedOpener = false
    private var plainDocHeaderInvalid = false
    private var pendingOffset = 0L
    private val thinkingStarts = ArrayDeque<Long>()

    /** 被丢弃（不作为正文显示）的畸形/未闭合工具调用数，供诊断与单测。 */
    var droppedMalformed: Int = 0
        private set

    override var stopRequested: Boolean = false
        private set

    override fun start(): List<StreamChunk> {
        check(!started) { "LocalToolCallAssembler 已启动" }
        started = true
        return listOf(StreamChunk.BlockStart(0, BlockType.TEXT))
    }

    override fun onToken(piece: String): List<StreamChunk> {
        check(started && !finished) { "LocalToolCallAssembler 状态非法：started=$started finished=$finished" }
        if (piece.isEmpty()) return emptyList()
        val out = ArrayList<StreamChunk>(2)
        val text = thinkCarry + piece
        // Keep one- and two-character tag prefixes together before handing them to ThinkTagSplitter.
        val carryLength = when {
            text.endsWith('<') -> 1
            THINK_TWO_CHAR_PREFIXES.any { text.endsWith(it) } -> 2
            else -> 0
        }
        thinkCarry = text.takeLast(carryLength)
        feedThink(text.dropLast(thinkCarry.length), out)
        out += drain(final = false)
        return out
    }

    override fun finish(reason: FinishReason, promptTokens: Int, generatedTokens: Int): List<StreamChunk> {
        if (finished) return emptyList()
        finished = true
        val out = ArrayList<StreamChunk>(4)
        feedThink(thinkCarry, out)
        think.flush().forEach { routeThink(it, out) }
        out += drain(final = true, finishReason = reason)
        if (visible.isEmpty() && calls.isEmpty() && droppedMalformed > 0) {
            leadingWhitespace.clear()
            emitText(MALFORMED_CALL_NOTICE, out)
        }
        out += StreamChunk.BlockEnd(0, ContentBlock.Text(visible.toString()))
        out += StreamChunk.Usage(TokenUsage(inputTokens = promptTokens, outputTokens = generatedTokens))
        out += StreamChunk.Finish(if (calls.isNotEmpty()) FinishReason.TOOL_CALLS else reason)
        return out
    }

    override fun error(failure: LlmFailure): List<StreamChunk> {
        if (finished) return emptyList()
        finished = true
        return listOf(StreamChunk.Error(failure), StreamChunk.Finish(FinishReason.ERROR))
    }

    private fun drain(final: Boolean, finishReason: FinishReason? = null): List<StreamChunk> {
        val stopped = finishReason == FinishReason.STOP
        val out = ArrayList<StreamChunk>(2)
        val bareStart = if (bareJsonPossible && !hasReasoning) pending.indexOfFirst { !it.isWhitespace() } else -1
        if (bareStart >= 0 && pending[bareStart] == '{') {
            forgetThinkingThrough(pendingOffset + bareStart)
            // Wait for STOP: seeing a closing brace is not enough to distinguish a tool call
            // from a normal JSON example followed by an explanation.
            if (pending.length <= MAX_BARE_JSON_CHARS) {
                if (!final) return out
                val raw = pending.toString()
                // With no tool marker to delimit it, a bare object must already be balanced.
                val root = parseToolJson(raw, closeContainers = false)
                if (root != null) {
                    val call = if (stopped && thinkingStarts.isEmpty()) parseBareCall(root) else null
                    if (call != null) emitCall(call, out) else emitText(raw, out)
                    pending.clear()
                    return out
                }
            }
            bareJsonPossible = false
        }
        while (true) {
            if (!capturing) {
                val idx = pending.indexOf(MARKER_OPEN)
                if (idx >= 0) {
                    if (idx > 0) emitText(pending.substring(0, idx), out)
                    val start = pendingOffset + idx
                    forgetThinkingThrough(start)
                    // A thought can also split the opening wrapper itself.
                    captureInterrupted = thinkingStarts.firstOrNull()?.let { it < start + MARKER_OPEN.length } == true
                    discardPrefix(idx + MARKER_OPEN.length)
                    bareJsonPossible = false
                    capturing = true
                    scanFrom = 0
                    format = null
                    captureHasRejectedOpener = false
                    plainDocHeaderInvalid = false
                    quoted = false
                    escaped = false
                    inParameter = false
                    continue
                }
                val safe = if (final) pending.length else pending.length - heldBackSuffix(pending, MARKER_OPEN)
                if (safe > 0) {
                    emitText(pending.substring(0, safe), out)
                    discardPrefix(safe)
                }
                forgetThinkingThrough(pendingOffset)
                break
            }

            val end = captureBoundary(final)
            if (end >= 0) {
                val explicitClose = pending.startsWith(MARKER_CLOSE, end)
                val close = if (explicitClose) end + MARKER_CLOSE.length else end
                // Without an explicit close, a thought before the next opener
                // cannot serve as evidence that the current call was complete.
                val interrupted = captureInterrupted || thinkingStarts.firstOrNull()?.let {
                    it < pendingOffset + close || (!explicitClose && it == pendingOffset + close)
                } == true
                val parsed = if (interrupted) null else parseCapture(
                    end, closeContainers = true, explicitClose = explicitClose,
                )
                if (!explicitClose && parsed == null) {
                    // An opening marker only ends a capture if the preceding call is complete.
                    // Otherwise it stays in the capture, ruling out the flat doc_write fallback.
                    captureHasRejectedOpener = true
                    scanFrom = end + MARKER_OPEN.length
                    continue
                }
                if (parsed == null) {
                    // WP-S3-F1b：畸形工具调用不作为正文显示。
                    droppedMalformed++
                    reportDrop(
                        end,
                        if (interrupted) DroppedCallReason.CAPTURE_INTERRUPTED_BY_THINKING else DroppedCallReason.PARSE_FAILED,
                        explicitClose,
                        finishReason,
                    )
                }
                // Leave the opening marker for the next capture.
                discardPrefix(close)
                capturing = false
                if (parsed != null) emitCall(parsed, out)
                continue
            }

            captureInterrupted = captureInterrupted || thinkingStarts.isNotEmpty()
            thinkingStarts.clear()
            if (final) {
                // STOP without a closing/next marker is not evidence for missing JSON delimiters.
                val parsed = if (stopped && !captureInterrupted) {
                    parseCapture(pending.length, closeContainers = false)
                } else null
                if (parsed != null) {
                    emitCall(parsed, out)
                } else {
                    val countDrop = captureInterrupted || !stopped || (calls.isEmpty() && pending.isNotBlank())
                    // On STOP, an empty or partial tail must not invalidate an emitted call.
                    if (countDrop) droppedMalformed++
                    reportDrop(
                        pending.length,
                        when {
                            captureInterrupted -> DroppedCallReason.CAPTURE_INTERRUPTED_BY_THINKING
                            !stopped -> DroppedCallReason.UNTERMINATED_NOT_STOPPED
                            !countDrop -> DroppedCallReason.EMPTY_OR_PARTIAL_TAIL
                            else -> DroppedCallReason.UNTERMINATED_AT_STOP
                        },
                        explicitClose = false,
                        finishReason = finishReason,
                    )
                }
                pending.clear()
                capturing = false
            }
            break
        }
        return out
    }

    /** Scan only new input and ignore outer markers inside argument values. */
    private fun captureBoundary(final: Boolean): Int {
        if (format == null) {
            while (scanFrom < pending.length && pending[scanFrom].isWhitespace()) scanFrom++
            if (scanFrom == pending.length) return -1
            format = when {
                pending[scanFrom] == '{' -> CallFormat.JSON
                pending.startsWith(XML_FUNCTION_OPEN, scanFrom) -> CallFormat.XML
                !final && partialMarker(XML_FUNCTION_OPEN) -> return -1
                else -> CallFormat.OTHER
            }
        }
        while (scanFrom < pending.length) {
            val ch = pending[scanFrom]
            if (format == CallFormat.JSON && quoted) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> quoted = false
                }
            } else if (format == CallFormat.JSON && ch == '"') {
                quoted = true
            } else if (ch == '<') {
                val parameterMarker = if (inParameter) XML_PARAM_CLOSE else XML_PARAM_OPEN
                if (!inParameter && (pending.startsWith(MARKER_CLOSE, scanFrom) ||
                        pending.startsWith(MARKER_OPEN, scanFrom))) return scanFrom
                if (format == CallFormat.XML && pending.startsWith(parameterMarker, scanFrom)) {
                    inParameter = !inParameter
                    scanFrom += parameterMarker.length
                    continue
                }
                if (!final && ((!inParameter && (partialMarker(MARKER_CLOSE) || partialMarker(MARKER_OPEN))) ||
                        (format == CallFormat.XML && partialMarker(parameterMarker)))) return -1
            }
            scanFrom++
        }
        return -1
    }

    private fun partialMarker(marker: String): Boolean {
        val remaining = pending.length - scanFrom
        return remaining < marker.length && (0 until remaining).all { pending[scanFrom + it] == marker[it] }
    }

    private fun reportDrop(end: Int, reason: DroppedCallReason, explicitClose: Boolean, finishReason: FinishReason?) {
        val sink = malformedSink ?: return
        runCatching {
            val limit = utf8SampleEnd(end)
            sink.onDropped(DroppedCallSample(
                rawText = pending.substring(0, limit),
                reason = reason,
                format = format?.diagnosticFormat ?: DroppedCallFormat.UNKNOWN,
                explicitCloseSeen = explicitClose,
                finishReason = finishReason,
                totalCharLength = end,
                truncated = limit < end,
            ))
        }
    }

    /** Bound work and bytes without copying the entire capture or splitting a surrogate pair. */
    private fun utf8SampleEnd(end: Int): Int {
        var index = 0
        var bytes = 0
        while (index < end) {
            val ch = pending[index]
            val pair = ch.isHighSurrogate() && index + 1 < end && pending[index + 1].isLowSurrogate()
            bytes += when {
                pair -> 4
                ch.code <= 0x7F -> 1
                ch.code <= 0x7FF -> 2
                else -> 3 // Conservative for an isolated surrogate (UTF-8 encoder replacement).
            }
            if (bytes > 32 * 1024) break
            index += if (pair) 2 else 1
        }
        return index
    }

    private enum class CallFormat(val diagnosticFormat: DroppedCallFormat) {
        JSON(DroppedCallFormat.JSON), XML(DroppedCallFormat.XML), OTHER(DroppedCallFormat.OTHER),
    }

    private fun emitText(text: String, out: MutableList<StreamChunk>) {
        if (text.isEmpty()) return
        // 多个工具调用之间的换行/空格不进入助手正文。
        if (calls.isNotEmpty() && text.isBlank()) return
        if (visible.isEmpty() && text.isBlank()) {
            leadingWhitespace.append(text)
            return
        }
        bareJsonPossible = false
        val body = leadingWhitespace.toString() + text
        leadingWhitespace.clear()
        visible.append(body)
        out += StreamChunk.TextDelta(0, body)
    }

    private fun feedThink(text: String, out: MutableList<StreamChunk>) {
        think.feed(text, onOpen = {
            // The raw stream cannot distinguish an unescaped argument tag from
            // the start of real reasoning. Record its boundary without splitting
            // this token's text batch; never route reasoning into the tool buffer.
            val offset = pendingOffset + pending.length
            if (thinkingStarts.lastOrNull() != offset) thinkingStarts.addLast(offset)
        }) { routeThink(it, out) }
    }

    private fun discardPrefix(count: Int) {
        pending.delete(0, count)
        pendingOffset += count
    }

    private fun forgetThinkingThrough(offset: Long) {
        while (thinkingStarts.firstOrNull()?.let { it <= offset } == true) thinkingStarts.removeFirst()
    }

    /** 思考块直接透传，正文继续交给 tool_call 扫描器。 */
    private fun routeThink(chunk: StreamChunk, out: MutableList<StreamChunk>) {
        when (chunk) {
            is StreamChunk.TextDelta -> pending.append(chunk.text)
            is StreamChunk.ReasoningDelta -> {
                if (hasReasoning || chunk.text.isNotBlank()) {
                    hasReasoning = true
                    out += chunk
                }
            }
            else -> out += chunk
        }
    }

    private fun parseBareCall(root: JsonObject): Pair<String, String>? {
        // Only the exact envelope for a tool offered on this turn is unambiguous.
        if (root.size != 2) return null
        val name = (root["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (name !in schemas) return null
        val args = (root["arguments"] ?: root["parameters"]) as? JsonObject ?: return null
        return name to args.toString()
    }

    private fun emitCall(call: Pair<String, String>, out: MutableList<StreamChunk>) {
        val index = calls.size + 1
        val id = "${callIdPrefix}_$index"
        val (name, args) = call
        val block = ContentBlock.ToolCall(id, name, args)
        calls += block
        out += StreamChunk.BlockStart(index, BlockType.TOOL_CALL)
        out += StreamChunk.ToolCallDelta(index, id, name, args)
        out += StreamChunk.BlockEnd(index, block)
    }

    private fun parseCapture(end: Int, closeContainers: Boolean, explicitClose: Boolean = false): Pair<String, String>? {
        if (format == CallFormat.OTHER) return parsePlainDocWrite(end)
        val raw = pending.substring(0, end)
        parseCall(raw, closeContainers, explicitClose)?.let { return it }
        return if (format == CallFormat.JSON && !captureHasRejectedOpener) parseFlatDocWriteResidue(raw) else null
    }

    /** A complete flat Qwen 4B doc_write followed by known wrapper residue, not JSON repair. */
    private fun parseFlatDocWriteResidue(raw: String): Pair<String, String>? {
        if (!hasPlainDocWriteSchema) return null
        val text = raw.trim()
        val objectEnd = firstJsonObjectEnd(text) ?: return null
        if (!hasFlatDocWriteResidue(text, objectEnd)) return null
        val prefix = text.substring(0, objectEnd)
        val root = parseJsonObject(prefix) ?: return null
        if (root.size != 3 || root["name"] != JsonPrimitive("doc_write")) return null
        val args = JsonObject(root - "name")
        if (!isDocWriteArgs(args) || !isUnambiguousJson(prefix, root)) return null
        return "doc_write" to args.toString()
    }

    /** Locate the end of the first object without interpreting braces inside strings. */
    private fun firstJsonObjectEnd(text: String): Int? {
        if (!text.startsWith('{')) return null
        var depth = 0
        var inString = false
        var escapedChar = false
        for (index in text.indices) {
            val ch = text[index]
            if (inString) {
                when {
                    escapedChar -> escapedChar = false
                    ch == '\\' -> escapedChar = true
                    ch == '"' -> inString = false
                }
            } else when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> if (--depth == 0) return index + 1
            }
        }
        return null
    }

    private fun hasFlatDocWriteResidue(text: String, start: Int): Boolean {
        if (start == text.length) return false
        var cursor = start
        var tokens = 0
        while (cursor < text.length) {
            if (++tokens > MAX_FLAT_DOC_RESIDUE_TOKENS) return false
            if (text[cursor].isWhitespace()) {
                // A contiguous whitespace run, including CRLF, is one token.
                do { cursor++ } while (cursor < text.length && text[cursor].isWhitespace())
            } else {
                val marker = FLAT_DOC_RESIDUE_MARKERS.firstOrNull { text.startsWith(it, cursor) } ?: return false
                cursor += marker.length
            }
        }
        return true
    }

    /** Only the captured doc_write grammar; outer tool markers still belong to captureBoundary. */
    private fun parsePlainDocWrite(end: Int): Pair<String, String>? {
        if (plainDocHeaderInvalid || !hasPlainDocWriteSchema) return null
        var trimmedEnd = end
        while (trimmedEnd > 0 && pending[trimmedEnd - 1].isWhitespace()) trimmedEnd--
        val docClose = trimmedEnd - PLAIN_DOC_CLOSE.length
        if (docClose <= 0 || !pending.startsWith(PLAIN_DOC_CLOSE, docClose)) return null
        val docLineEnd = beforeLineBreak(docClose)
        val contentClose = docLineEnd - PLAIN_CONTENT_CLOSE.length
        if (contentClose <= 0 || !pending.startsWith(PLAIN_CONTENT_CLOSE, contentClose)) return null
        val contentEnd = beforeLineBreak(contentClose)
        if (contentEnd < 0) return null

        // Check the fixed suffix first: rejected nested openers must not copy or scan the body.
        // Once this suffix is present, an invalid header cannot be repaired by appending text.
        val (title, contentStart) = parsePlainDocWriteHeader(contentEnd) ?: run {
            plainDocHeaderInvalid = true
            return null
        }
        val args = JsonObject(mapOf(
            "title" to JsonPrimitive(title),
            "content" to JsonPrimitive(pending.substring(contentStart, contentEnd)),
        ))
        return if (isDocWriteArgs(args)) "doc_write" to args.toString() else null
    }

    private fun parsePlainDocWriteHeader(contentEnd: Int): Pair<String, Int>? {
        val nameStart = pending.indexOfFirst { !it.isWhitespace() }
        if (!pending.startsWith("doc_write", nameStart)) return null
        val nameEnd = nameStart + "doc_write".length
        val titleLine = when {
            pending.startsWith("\r\n", nameEnd) -> nameEnd + 2
            pending.startsWith(NL, nameEnd) -> nameEnd + 1
            else -> return null
        }
        if (!pending.startsWith("title=", titleLine)) return null
        val titleStart = titleLine + "title=".length
        val titleBreak = pending.indexOf(NL, titleStart)
        if (titleBreak !in titleStart until contentEnd) return null
        val contentLine = titleBreak + 1
        val contentStart = contentLine + "content=".length
        if (contentStart > contentEnd || !pending.startsWith("content=", contentLine)) return null
        val title = pending.substring(titleStart, beforeLineBreak(contentLine))
        if ('\r' in title || title.isBlank()) return null
        return title.trim() to contentStart
    }

    /** Return the end of the preceding line, excluding its LF or CRLF, or -1. */
    private fun beforeLineBreak(lineStart: Int): Int {
        val lf = lineStart - 1
        if (lf < 0 || pending[lf] != '\n') return -1
        return if (lf > 0 && pending[lf - 1] == '\r') lf - 1 else lf
    }

    private fun parseCall(raw: String, closeContainers: Boolean, explicitClose: Boolean = false): Pair<String, String>? {
        val text = raw.trim()
        if (text.startsWith(XML_FUNCTION_OPEN)) return parseXmlCall(text)
        // Do not infer a tool name from <tool_code>, loose text, or the available tool list.
        if (!text.startsWith('{')) return null

        parseJsonObject(text)?.let { root ->
            return parseCanonicalCall(root)
                ?: parse4bEnvelope(root)?.takeIf { isUnambiguousJson(text, root) }
        }
        if (explicitClose) parse4bTail(text)?.let { return it }
        parseRepairedToolJson(text, closeContainers)?.let { return parseCanonicalCall(it) }

        // Existing 2B STOP recovery: allow exactly the missing outer brace of the
        // captured content-wrapped doc_write variant. This does not apply to 4B envelopes.
        if (closeContainers) return null
        val repaired = parseToolJson(text.removeSuffix("</think>").trimEnd() + "}", closeContainers = false)
            ?: return null
        if (repaired.size != 2 || repaired["name"] != JsonPrimitive("doc_write") || "doc_write" !in schemas) return null
        val wrapped = repaired["arguments"] as? JsonObject ?: return null
        return "doc_write" to (unwrapDocWrite(wrapped)?.toString() ?: return null)
    }

    private fun parseCanonicalCall(root: JsonObject): Pair<String, String>? {
        val name = (root["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: return null
        if (name !in schemas) return null
        val args = when (val el = root["arguments"] ?: root["parameters"]) {
            is JsonObject -> el
            is JsonPrimitive -> el.takeIf { it.isString && it.content.trimStart().startsWith('{') }
                ?.let { ToolArguments.objectOrNull(it.content) }
            else -> null
        } ?: return null
        return name to (if (name == "doc_write") unwrapDocWrite(args) ?: args else args).toString()
    }

    /** Qwen3.5-4B variants are allowed only inside a tagged call and with complete JSON. */
    private fun parse4bEnvelope(root: JsonObject): Pair<String, String>? {
        if ("name" in root) {
            if (root.size != 3 || root["name"] != JsonPrimitive("doc_write") || "doc_write" !in schemas) return null
            val args = JsonObject(root - "name")
            return if (isDocWriteArgs(args)) "doc_write" to args.toString() else null
        }
        val (name, value) = root.entries.singleOrNull() ?: return null
        if (name == "arguments" || name == "parameters" || name !in schemas || value !is JsonObject) return null
        if (name == "doc_write" && !isDocWriteArgs(value)) return null
        return name to value.toString()
    }

    private fun parse4bTail(text: String): Pair<String, String>? {
        // Captures 4B-7/8: strip exactly one known suffix before an explicit </tool_call>.
        // Do not chain this with envelope, container, or string repairs.
        val prefix = when {
            text.endsWith("</arg_value>") -> text.removeSuffix("</arg_value>")
            text.endsWith('}') -> text.dropLast(1)
            else -> return null
        }.trimEnd()
        val root = parseJsonObject(prefix) ?: return null
        if (root.size != 2 || root["name"] != JsonPrimitive("doc_write") || "doc_write" !in schemas) return null
        val args = root["arguments"] as? JsonObject ?: return null
        if (!isDocWriteArgs(args) || !isUnambiguousJson(prefix, root)) return null
        return "doc_write" to args.toString()
    }

    private fun isDocWriteArgs(args: JsonObject): Boolean = args.size == 2 &&
        listOf("title", "content").all { (args[it] as? JsonPrimitive)?.let { p -> p.isString && p.content.isNotBlank() } == true }

    // Json.parseToJsonElement accepts some non-JSON literals and collapses duplicate
    // keys. Keep legacy parsing unchanged, but require unambiguous JSON for 4B recovery.
    private fun isUnambiguousJson(text: String, root: JsonObject): Boolean {
        var quoted = false
        var escaped = false
        var colons = 0
        for (ch in text) {
            if (quoted) {
                if (ch < ' ') return false
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> quoted = false
                }
            } else if (ch == '"') {
                quoted = true
            } else if (ch == ':') {
                colons++
            }
        }
        return !quoted && colons == countStrictObjectEntries(root)
    }

    // A colon outside strings must belong to one JSON member. More colons than
    // parsed members means duplicate keys; a negative count rejects bare literals.
    private fun countStrictObjectEntries(value: JsonElement): Int {
        val children = when (value) {
            is JsonObject -> value.values
            is JsonArray -> value
            is JsonPrimitive -> return if (value.isString || value.content in JSON_LITERALS ||
                JSON_NUMBER.matches(value.content)) 0 else -1
        }
        var count = if (value is JsonObject) value.size else 0
        for (child in children) {
            val entries = countStrictObjectEntries(child)
            if (entries < 0) return -1
            count += entries
        }
        return count
    }

    // Qwen sometimes puts `title\n{"title":...,"content":...}` inside arguments.content.
    // Recover only when both titles agree and the complete inner object supplies both strings.
    private fun unwrapDocWrite(args: JsonObject): JsonObject? {
        if (args.size != 1) return null
        val wrapper = (args["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val newline = wrapper.indexOf('\n')
        if (newline <= 0) return null
        val prefix = wrapper.substring(0, newline).trim()
        val inner = wrapper.substring(newline + 1).trim().takeIf { it.startsWith('{') } ?: return null
        val fields = ToolArguments.objectOrNull(inner) ?: return null
        val content = (fields["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return fields.takeIf {
            it.size == 2 && prefix.isNotEmpty() && it["title"] == JsonPrimitive(prefix) && !content.isNullOrBlank()
        }
    }

    private fun parseJsonObject(text: String): JsonObject? =
        runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private fun parseToolJson(raw: String, closeContainers: Boolean): JsonObject? =
        parseJsonObject(raw) ?: parseRepairedToolJson(raw, closeContainers)

    private fun parseRepairedToolJson(raw: String, closeContainers: Boolean): JsonObject? {
        val repaired = repairToolJson(raw, closeContainers) ?: return null
        return parseJsonObject(repaired)?.takeIf { (it["name"] as? JsonPrimitive)?.isString == true }
    }

    private fun repairToolJson(raw: String, closeContainers: Boolean): String? {
        val text = raw.trim().removeSuffix("</think>").trimEnd()
        if (!text.startsWith('{')) return null
        val closers = ArrayDeque<Char>()
        val repaired = StringBuilder(text.length)
        var inString = false
        var escapedChar = false
        for (ch in text) {
            if (inString) {
                when {
                    escapedChar -> escapedChar = false
                    ch == '\\' -> escapedChar = true
                    ch == '"' -> inString = false
                    ch == '\n' || ch == '\r' || ch == '\t' -> {
                        repaired.append(when (ch) {
                            '\n' -> "\\n"
                            '\r' -> "\\r"
                            else -> "\\t"
                        })
                        continue
                    }
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> closers.addLast('}')
                    '[' -> closers.addLast(']')
                    '}', ']' -> if (closers.removeLastOrNull() != ch) return null
                }
            }
            repaired.append(ch)
        }
        if (inString || (!closeContainers && closers.isNotEmpty())) return null
        while (closers.isNotEmpty()) repaired.append(closers.removeLast())
        return repaired.toString().takeUnless { it == raw }
    }

    /** 解析 `<function=NAME><parameter=KEY>VALUE</parameter>…</function>`；结构不完整返回 null。 */
    private fun parseXmlCall(text: String): Pair<String, String>? {
        val nameEnd = text.indexOf('>')
        if (nameEnd < 0) return null
        val name = text.substring(XML_FUNCTION_OPEN.length, nameEnd).trim()
        val schema = schemas[name] ?: return null
        val bodyEnd = text.lastIndexOf(XML_FUNCTION_CLOSE)
        if (bodyEnd < nameEnd) return null
        if (text.substring(bodyEnd + XML_FUNCTION_CLOSE.length).isNotBlank()) return null
        val properties = (ToolArguments.objectOrNull(schema.parametersJson)?.get("properties") as? JsonObject).orEmpty()
        val args = LinkedHashMap<String, JsonElement>()
        var cursor = nameEnd + 1
        while (cursor < bodyEnd) {
            while (cursor < bodyEnd && text[cursor].isWhitespace()) cursor++
            if (cursor == bodyEnd) break
            if (!text.startsWith(XML_PARAM_OPEN, cursor)) return null
            val keyEnd = text.indexOf('>', cursor)
            if (keyEnd !in (cursor + XML_PARAM_OPEN.length) until bodyEnd) return null
            val key = text.substring(cursor + XML_PARAM_OPEN.length, keyEnd).trim().takeIf { it.isNotEmpty() } ?: return null
            val valueEnd = text.indexOf(XML_PARAM_CLOSE, keyEnd + 1)
            if (valueEnd < 0 || valueEnd + XML_PARAM_CLOSE.length > bodyEnd || key in args) return null
            // 模板在值两侧各加一个换行；只去掉这对换行，不动值内部空白。
            val value = text.substring(keyEnd + 1, valueEnd).removePrefix(NL).removeSuffix(NL)
            val type = ((properties[key] as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull
            args[key] = if (type == "string") JsonPrimitive(value) else xmlValue(value)
            cursor = valueEnd + XML_PARAM_CLOSE.length
        }
        return name to JsonObject(args).toString()
    }

    /** 参数值：合法 JSON 的数字/布尔/null/对象/数组按 JSON 取，其余一律当字符串。 */
    private fun xmlValue(value: String): JsonElement {
        val t = value.trim()
        val looksJson = t == "true" || t == "false" || t == "null" ||
            t.startsWith("{") || t.startsWith("[") || JSON_NUMBER.matches(t)
        if (looksJson) {
            runCatching { Json.parseToJsonElement(t) }.getOrNull()?.let { return it }
        }
        return JsonPrimitive(value)
    }

    /** buffer 尾部最长有多少字符是 marker 的真前缀（避免把标签切进正文）。 */
    private fun heldBackSuffix(buffer: CharSequence, marker: String): Int {
        val limit = minOf(marker.length - 1, buffer.length)
        for (k in limit downTo 1) {
            if (buffer.subSequence(buffer.length - k, buffer.length).toString() == marker.substring(0, k)) {
                return k
            }
        }
        return 0
    }

    companion object {
        const val MARKER_OPEN = "<tool_call>"
        const val MARKER_CLOSE = "</tool_call>"
        private const val XML_FUNCTION_OPEN = "<function="
        private const val XML_FUNCTION_CLOSE = "</function>"
        private const val XML_PARAM_OPEN = "<parameter="
        private const val XML_PARAM_CLOSE = "</parameter>"
        private const val PLAIN_DOC_CLOSE = "</doc_write>"
        private const val PLAIN_CONTENT_CLOSE = "</content>"
        private const val NL = "\n"
        private const val MAX_BARE_JSON_CHARS = 64 * 1024
        private const val MAX_FLAT_DOC_RESIDUE_TOKENS = 4
        private val FLAT_DOC_RESIDUE_MARKERS = listOf("\\n", PLAIN_CONTENT_CLOSE, "</p>", PLAIN_DOC_CLOSE)
        private const val MALFORMED_CALL_NOTICE = "本机模型的工具调用格式有误，未执行。可以重试，或换用在线模型。"
        private val THINK_TWO_CHAR_PREFIXES = listOf("<t", "</", "<|")
        private val JSON_NUMBER = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")
        private val JSON_LITERALS = setOf("true", "false", "null")
    }
}
