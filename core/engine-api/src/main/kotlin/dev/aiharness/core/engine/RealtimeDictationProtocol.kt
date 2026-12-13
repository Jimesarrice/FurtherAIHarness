package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationResultGate.Inbound
import dev.aiharness.core.engine.RealtimeDictationResultGate.Token
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Unwired recognizer for the SP20B Qwen realtime synthetic fixtures, not a provider client.
 * Serialize all calls and application of returned events on one owner; bind the original [Token]
 * to callbacks from that capture's single originating source. [begin] and [revoke] invalidate the
 * previous/target capture now; the owner must separately cancel the old [SpeechInputSession].
 * Never use finish intent for Stop.
 *
 * Local fail-closed subset (not provider ordering, delivery or replay guarantees):
 * - One created -> local update intent -> updated with the same exact session.id. A documented
 *   finished frame has no session field; it is bound by the original token and explicit local
 *   finish intent after the handshake. As a local defensive check, if a session field is supplied,
 *   it must contain the exact session.id. No event_id correlation.
 * - A commit chain supplies sentence order: the first previous_item_id must be explicitly null;
 *   each new commit names the last finalized item as predecessor. No buffering or lookahead.
 *   One unresolved item, with one nonnegative Int content_index bound by its first text/final.
 *   A final may arrive without a partial; text cannot arrive without a commit. Previews require
 *   both string fields (text and stash, which may be empty), and replace the previous preview.
 *   Exact commit/final replays are harmless but metered; a partial cannot reopen a final. Event IDs or arrival
 *   of arbitrary item metadata never determine order or deduplication.
 * - Only the listed lifecycle metadata is ignored (no imposed order or use of its bindings).
 *   Extra fields are unused, but the whole JSON frame is syntax-, duplicate- and size-checked.
 */
internal class RealtimeDictationProtocol(
    private val gate: RealtimeDictationResultGate = RealtimeDictationResultGate(),
    private val maxFrames: Int = MAX_FRAMES,
    private val maxItems: Int = MAX_ITEMS,
) {
    private enum class Phase { AWAIT_CREATED, AWAIT_UPDATE_INTENT, AWAIT_UPDATED, ACTIVE, FINISHING }

    private class Item(val id: String) {
        var contentIndex: Int? = null
        var finalized = false
    }

    private class Capture(val token: Token) {
        var phase = Phase.AWAIT_CREATED
        var sessionId: String? = null
        var frameCount = 0
        val items = mutableListOf<Item>()
    }

    private var current: Capture? = null

    fun begin(): Token = gate.begin().also { current = Capture(it) }

    fun revoke(token: Token): Boolean {
        if (captureFor(token) == null) return false
        current = null
        return gate.revoke(token)
    }

    /** Records a local synthetic protocol action; false means stale or not in the required phase. */
    fun recordUpdateIntent(token: Token): Boolean = advance(token, Phase.AWAIT_UPDATE_INTENT, Phase.AWAIT_UPDATED)

    fun admitsFixtureAudio(token: Token): Boolean = captureFor(token)?.phase == Phase.ACTIVE

    /** Explicit protocol finish only; does not revoke or promise that pending audio will finalize. */
    fun recordFinishIntent(token: Token): Boolean = advance(token, Phase.ACTIVE, Phase.FINISHING)

    fun onEof(token: Token): SpeechInputEvent? = captureFor(token)?.let { forward(it, Inbound.AbnormalEof) }

    fun onFrame(token: Token, frame: String): SpeechInputEvent? {
        val capture = captureFor(token) ?: return null // Before inspecting or charging even an invalid frame.
        if (++capture.frameCount > maxFrames) return fail(capture)
        val event = parseObject(frame) ?: return fail(capture)
        return when (event.string("type", MAX_TYPE_UNITS)) {
            "session.created" -> {
                val id = event.sessionId() ?: return fail(capture)
                if (capture.phase != Phase.AWAIT_CREATED) return fail(capture)
                capture.sessionId = id
                capture.phase = Phase.AWAIT_UPDATE_INTENT
                null
            }
            "session.updated" -> {
                if (capture.phase != Phase.AWAIT_UPDATED || event.sessionId() != capture.sessionId) return fail(capture)
                capture.phase = Phase.ACTIVE
                null
            }
            "session.finished" -> {
                if (capture.phase != Phase.FINISHING || capture.items.lastOrNull()?.finalized == false) return fail(capture)
                if ("session" in event && event.sessionId() != capture.sessionId) return fail(capture)
                forward(capture, Inbound.CleanEnd) // The gate also requires a nonblank final.
            }
            "input_audio_buffer.committed" -> onCommit(capture, event)
            "conversation.item.input_audio_transcription.text" -> onTranscript(capture, event, final = false)
            "conversation.item.input_audio_transcription.completed" -> onTranscript(capture, event, final = true)
            "input_audio_buffer.speech_started", "input_audio_buffer.speech_stopped", "conversation.item.created" -> null
            "error", "conversation.item.input_audio_transcription.failed" -> fail(capture)
            else -> fail(capture)
        }
    }

    private fun onCommit(capture: Capture, event: JsonObject): SpeechInputEvent? {
        if (!capture.acceptsItems()) return fail(capture)
        val id = event.id("item_id") ?: return fail(capture)
        val predecessor = if (event["previous_item_id"] === JsonNull) null
            else event.id("previous_item_id") ?: return fail(capture)
        val items = capture.items
        val index = items.indexOfFirst { it.id == id }
        if (index >= 0) {
            return if (predecessor == items.getOrNull(index - 1)?.id) null else fail(capture)
        }
        val tail = items.lastOrNull()
        if (items.size >= maxItems || tail?.finalized == false || predecessor != tail?.id) return fail(capture)
        items.add(Item(id))
        return null
    }

    private fun onTranscript(capture: Capture, event: JsonObject, final: Boolean): SpeechInputEvent? {
        if (!capture.acceptsItems()) return fail(capture)
        val id = event.id("item_id") ?: return fail(capture)
        val contentIndex = event.contentIndex() ?: return fail(capture)
        val index = capture.items.indexOfFirst { it.id == id }
        val item = capture.items.getOrNull(index) ?: return fail(capture)
        if (item.contentIndex != null && item.contentIndex != contentIndex) return fail(capture)
        val inbound = if (final) {
            val transcript = event.string("transcript", MAX_TEXT_UNITS) ?: return fail(capture)
            Inbound.Final(index, transcript)
        } else {
            val text = event.string("text", MAX_TEXT_UNITS) ?: return fail(capture)
            val stash = event.string("stash", MAX_TEXT_UNITS) ?: return fail(capture)
            if (text.length + stash.length > MAX_TEXT_UNITS) return fail(capture)
            Inbound.Partial(index, text + stash)
        }
        val result = forward(capture, inbound)
        if (result !is SpeechInputEvent.Failed) {
            item.contentIndex = contentIndex
            if (final) item.finalized = true
        }
        return result
    }

    private fun Capture.acceptsItems() = phase == Phase.ACTIVE || phase == Phase.FINISHING

    private fun captureFor(token: Token): Capture? = current?.takeIf { it.token === token }

    private fun advance(token: Token, from: Phase, to: Phase): Boolean {
        val capture = captureFor(token) ?: return false
        if (capture.phase != from) return false
        capture.phase = to
        return true
    }

    private fun fail(capture: Capture) = forward(capture, Inbound.SourceFailure)

    private fun forward(capture: Capture, inbound: Inbound): SpeechInputEvent? = gate.onResult(capture.token, inbound).also {
        if (it is SpeechInputEvent.Failed || it == SpeechInputEvent.Completed) current = null
    }

    private companion object {
        const val MAX_FRAME_UNITS = 16_384 // UTF-16 units of the supplied String, not a transport limit.
        const val MAX_DEPTH = 8
        const val MAX_FRAMES = 384 // Includes handshake, ignored metadata, and every replay.
        const val MAX_ID_UNITS = 128
        const val MAX_TYPE_UNITS = 64
        const val MAX_ITEMS = 32
        const val MAX_TEXT_UNITS = 1_024 // The result gate also limits total final text and text updates.
        val number = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
        val unsignedInt = Regex("0|[1-9][0-9]*")

        fun JsonObject.sessionId() = (this["session"] as? JsonObject)?.id("id")

        fun JsonObject.id(key: String) = string(key, MAX_ID_UNITS)?.takeUnless { it.isBlank() }

        fun JsonObject.string(key: String, maxUnits: Int): String? {
            val primitive = this[key] as? JsonPrimitive ?: return null
            if (!primitive.isString) return null
            return primitive.content.takeIf { it.length <= maxUnits && it.hasPairedSurrogates() }
        }

        fun JsonObject.contentIndex(): Int? {
            val primitive = this["content_index"] as? JsonPrimitive ?: return null
            if (primitive.isString || !unsignedInt.matches(primitive.content)) return null
            return primitive.content.toIntOrNull()
        }

        fun String.hasPairedSurrogates(): Boolean {
            var i = 0
            while (i < length) {
                val ch = this[i++]
                if (ch.isHighSurrogate()) {
                    if (i == length || !this[i++].isLowSurrogate()) return false
                } else if (ch.isLowSurrogate()) return false
            }
            return true
        }

        fun parseObject(frame: String): JsonObject? {
            if (frame.length > MAX_FRAME_UNITS) return null
            return try {
                checkLexicalBounds(frame)
                Json.parseToJsonElement(frame) as? JsonObject
            } catch (_: IllegalArgumentException) {
                // SerializationException can contain original input; never surface it or its message.
                null
            }
        }

        /** Bound nesting before the JSON reader and check keys before its tree drops duplicates. */
        fun checkLexicalBounds(frame: String) {
            val scopes = mutableListOf<MutableSet<String>?>()
            var i = 0
            while (i < frame.length) {
                when (val ch = frame[i]) {
                    ' ', '\t', '\r', '\n', ':', ',' -> i++
                    '{', '[' -> {
                        require(scopes.size < MAX_DEPTH)
                        scopes.add(if (ch == '{') mutableSetOf() else null)
                        i++
                    }
                    '}', ']' -> {
                        require(scopes.isNotEmpty() && (scopes.last() != null) == (ch == '}'))
                        scopes.removeAt(scopes.lastIndex)
                        i++
                    }
                    '"' -> {
                        val start = i++
                        while (true) {
                            require(i < frame.length)
                            val c = frame[i++]
                            require(c >= ' ')
                            if (c == '"') break
                            if (c == '\\') {
                                require(i < frame.length && frame[i] >= ' ')
                                i++
                            }
                        }
                        var next = i
                        while (next < frame.length && frame[next] in " \t\r\n") next++
                        if (next < frame.length && frame[next] == ':') {
                            val keys = requireNotNull(scopes.lastOrNull())
                            val key = (Json.parseToJsonElement(frame.substring(start, i)) as JsonPrimitive).content
                            require(keys.add(key)) // Escaped spellings of the same name collide.
                        }
                    }
                    else -> {
                        val start = i
                        while (i < frame.length && frame[i] !in " \t\r\n{}[]:,\"") i++
                        val token = frame.substring(start, i)
                        require(token == "true" || token == "false" || token == "null" || number.matches(token))
                    }
                }
            }
            require(scopes.isEmpty())
        }
    }
}
