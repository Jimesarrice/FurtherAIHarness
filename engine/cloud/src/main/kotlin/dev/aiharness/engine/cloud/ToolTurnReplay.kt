package dev.aiharness.engine.cloud

import kotlinx.serialization.json.JsonArray
import okio.ByteString.Companion.encodeUtf8

/** Keeps provider-signed items in memory for tool continuations on the same adapter. */
internal class ToolTurnReplay {
    data class Key(val model: String, val sessionId: String?, val prefixHash: String, val callIds: List<String>)

    private val turns = LinkedHashMap<Key, JsonArray>()

    @Synchronized
    fun get(key: Key): JsonArray? = turns[key]

    @Synchronized
    fun put(key: Key, output: JsonArray) {
        turns[key] = output
        if (turns.size > 32) turns.remove(turns.keys.first())
    }

    companion object {
        fun key(model: String, sessionId: String?, prefix: String, callIds: List<String>): Key =
            Key(model, sessionId, prefix.encodeUtf8().sha256().hex(), callIds)
    }
}
