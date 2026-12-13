package dev.aiharness.device

import android.content.Context
import dev.aiharness.core.data.archive.ArchiveFileKey
import dev.aiharness.core.data.archive.MAX_ARCHIVE_FILES
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.EventEntity
import dev.aiharness.core.data.session.SessionEventCodec
import dev.aiharness.core.engine.ChatMedia
import dev.aiharness.core.session.SessionEvent
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.*

internal class SessionMediaFiles(context: Context, private val db: AiHarnessDatabase) {
    private val roots = mapOf(
        "cache" to File(context.cacheDir.canonicalFile, "chat-attachments"),
        "imported" to File(context.filesDir.canonicalFile, "agent-files/chat-media"),
        "generated" to File(context.filesDir.canonicalFile, "agent-files/generated"),
    )
    // Android can expose a trusted app directory through two equivalent base path spellings.
    private val archivePrefixes = buildMap {
        for ((kind, directory) in roots) put(directory.path + File.separator, kind)
        put(File(context.cacheDir.absoluteFile, "chat-attachments").path + File.separator, "cache")
        put(File(context.filesDir.absoluteFile, "agent-files/chat-media").path + File.separator, "imported")
        put(File(context.filesDir.absoluteFile, "agent-files/generated").path + File.separator, "generated")
    }
    private val taskRoot = File(context.filesDir, "media-tasks")
    private val generatedName = Regex("[a-f0-9-]{36}\\.[a-z0-9]+")

    data class Source(val root: String, val file: File, val shared: Boolean) {
        val stamp get() = "${root}/${file.name}:${file.length()}:${file.lastModified()}:$shared"
    }

    fun target(root: String, name: String): File {
        require(name.isNotBlank() && name !in setOf(".", "..") && name.none { it == '/' || it == '\\' || it == '\u0000' })
        val dir = roots[root] ?: error("未知的附件存储目录")
        val file = File(dir, name)
        require(dir.canonicalFile == dir && !Files.isSymbolicLink(file.toPath()) && file.canonicalFile == file) { "附件路径发生变化" }
        return file
    }

    /** Interpret only known application paths, even when the required file has disappeared. */
    fun archiveSources(events: List<EventEntity>): Map<ArchiveFileKey, File> {
        val paths = linkedSetOf<String>()
        fun path(value: String) {
            // No canonicalization or I/O until the parent matches a controlled root lexically.
            if (archivePrefixes.keys.any { value.startsWith(it) }) paths += value
        }
        fun notes(text: String) {
            text.lineSequence().filter { it.startsWith("[附件] ") }.forEach { line ->
                val location = archivePrefixes.keys.firstOrNull { it in line }
                    ?: return@forEach
                path(location + line.substringAfter(location).substringBeforeLast("（"))
            }
        }
        fun inspect(value: JsonElement, depth: Int = 0) {
            require(depth <= 64) { "事件附件引用超过解析深度" }
            when (value) {
                is JsonObject -> value.values.forEach { inspect(it, depth + 1) }
                is JsonArray -> value.forEach { inspect(it, depth + 1) }
                is JsonPrimitive -> if (value.isString) {
                    path(value.content)
                    notes(value.content)
                }
            }
        }
        for (row in events) {
            if (row.type == dev.aiharness.core.data.session.SessionEventTypes.TOOL_APPROVAL) continue
            when (val event = SessionEventCodec.decode(row.type, row.payloadJson)) {
                is SessionEvent.UserMessage -> {
                    paths += event.attachmentPaths; paths += event.imagePaths
                    paths += event.media.map { it.path }; notes(event.content)
                }
                is SessionEvent.InboxPut -> with(event.input) {
                    paths += attachmentPaths; paths += imagePaths; paths += media.map { it.path }; notes(text)
                }
                is SessionEvent.ToolResult -> if (!event.isError) {
                    paths += event.media.map { it.path }
                    runCatching { Json.parseToJsonElement(event.content) }.getOrNull()?.let { inspect(it) }
                }
                else -> Unit
            }
            runCatching { Json.parseToJsonElement(row.payloadJson) }.getOrNull()?.let { inspect(it) }
        }
        return buildMap {
            for (path in paths) {
                val (prefix, root) = archivePrefixes.entries.firstOrNull { path.startsWith(it.key) } ?: continue
                val name = path.removePrefix(prefix)
                // Non-generated workspace entries inside generated/ are not owned by chat.
                if (root == "generated" && (!generatedName.matches(name) || ChatMedia.mimeForName(name) == null)) continue
                val key = ArchiveFileKey(root, name)
                key.validate()
                put(key, target(key.root, key.name))
                require(size <= MAX_ARCHIVE_FILES)
            }
        }
    }

    private fun owned(raw: String): Pair<String, File>? = runCatching {
        val input = File(raw)
        if (!input.isAbsolute || !input.isFile || Files.isSymbolicLink(input.toPath())) return null
        val canonical = input.canonicalFile
        val root = roots.entries.firstOrNull { it.value == canonical.parentFile } ?: return null
        if (root.key == "generated" && (!generatedName.matches(canonical.name) || ChatMedia.mimeForName(canonical.name) == null)) return null
        root.key to target(root.key, canonical.name)
    }.getOrNull()

    suspend fun sources(id: String, events: List<EventEntity>, meeting: Boolean): List<Source> {
        val paths = linkedSetOf<String>()
        val calls = mutableMapOf<String, String>()
        for (row in events) {
            when(val event = SessionEventCodec.decode(row.type, row.payloadJson)) {
                is SessionEvent.AssistantStep -> event.toolCalls.forEach { calls[it.id] = it.name }
                is SessionEvent.UserMessage -> {
                    paths += event.imagePaths
                    paths += event.media.filter{it.sessionOwned}.map{it.path}
                }
                is SessionEvent.InboxPut -> {
                    paths += event.input.imagePaths
                    paths += event.input.media.filter{it.sessionOwned}.map{it.path}
                }
                is SessionEvent.ToolResult -> if (!event.isError) {
                    paths += event.media.filter{it.sessionOwned}.map{it.path}
                    if (calls[event.callId] == "media_download") legacyDownload(event.content)?.let(paths::add)
                }
                else -> Unit
            }
        }
        if (meeting) roots.getValue("cache").listFiles().orEmpty().filter { file -> events.any{references(it,file.path)} }.forEach{paths+=it.path}
        taskRoot.listFiles().orEmpty().asSequence().filter{it.isFile && it.extension=="json" && it.length()<=512*1024}.forEach { file ->
            val record = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrNull() ?: return@forEach
            if (record.s("session_id") == id) record["downloads"]?.let { downloads ->
                (downloads as? JsonArray).orEmpty().filterIsInstance<JsonObject>().forEach { paths += it.s("path") }
            }
        }
        val candidates = paths.mapNotNull(::owned).distinctBy { it.second.path }.sortedBy{it.second.path}
        if (candidates.isEmpty()) return emptyList()
        val otherEvents = db.eventDao().sessionIds().filter{it!=id}.flatMap{db.eventDao().list(it)}
        return candidates.map { (root,file) ->
            val rawPath = paths.firstOrNull { path -> runCatching { File(path).canonicalFile == file }.getOrDefault(false) }.orEmpty()
            Source(root,file,otherEvents.any{references(it,file.path) || rawPath.isNotEmpty() && references(it,rawPath)})
        }
    }

    private fun legacyDownload(content: String): String? = runCatching {
        val record = Json.parseToJsonElement(content).jsonObject
        val path = record.s("path")
        path.takeIf{record.s("id").matches(Regex("[a-f0-9-]{36}")) && owned(path)?.first=="generated"}
    }.getOrNull()

    private fun references(row: EventEntity, path: String): Boolean =
        row.payloadJson.contains(path) || row.payloadJson.contains(JsonPrimitive(path).toString().removeSurrounding("\""))
}
