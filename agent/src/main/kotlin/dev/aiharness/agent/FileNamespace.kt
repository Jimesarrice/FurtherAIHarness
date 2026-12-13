package dev.aiharness.agent

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import kotlinx.serialization.json.*

/** Namespace operations for complete regular files, not a general file-move API. */
interface FileNamespace {
    data class Parent(val directory: File, val id: String) {
        fun entry(name: String): File {
            require(name.isNotEmpty() && name !in setOf(".", "..") && '/' !in name && '\u0000' !in name)
            return File(directory, name)
        }
    }
    enum class Outcome { MOVED, EXISTS, NOT_MOVED, UNCERTAIN }

    fun requireAvailable()
    fun bind(directory: File): Parent
    /** True only when both currently bound directory FDs refer to the same mount. */
    fun sameMount(first: Parent, second: Parent): Boolean
    /** Prove ENOENT in this exact directory, never underneath a replacement directory. */
    fun absent(parent: Parent, name: String): Boolean
    /** No-follow regular-file identity including device, inode, length and mtime, but not ctime. */
    fun stamp(parent: Parent, name: String): String
    fun open(parent: Parent, name: String, stamp: String): InputStream
    fun move(source: Parent, name: String, stamp: String, target: Parent, newName: String): Outcome
    fun sync(parent: Parent)
    fun remove(parent: Parent, name: String, stamp: String)

    object Unavailable : FileNamespace {
        override fun requireAvailable(): Nothing = throw UnsupportedOperationException("FILE_NAMESPACE_UNAVAILABLE")
        override fun bind(directory: File): Nothing = requireAvailable()
        override fun sameMount(first: Parent, second: Parent): Nothing = requireAvailable()
        override fun absent(parent: Parent, name: String): Nothing = requireAvailable()
        override fun stamp(parent: Parent, name: String): Nothing = requireAvailable()
        override fun open(parent: Parent, name: String, stamp: String): Nothing = requireAvailable()
        override fun move(source: Parent, name: String, stamp: String, target: Parent, newName: String): Nothing = requireAvailable()
        override fun sync(parent: Parent): Nothing = requireAvailable()
        override fun remove(parent: Parent, name: String, stamp: String): Nothing = requireAvailable()
    }
}

internal data class FileEvidence(val stamp: String, val sha: String, val bytes: Long) {
    fun encode() = buildJsonObject { put("stamp", stamp); put("sha", sha); put("bytes", bytes) }
    companion object {
        fun read(json: JsonObject) = FileEvidence(json.str("stamp"), json.str("sha"), json.num("bytes", -1)).also {
            check(it.stamp.isNotBlank() && it.sha.matches(Regex("[0-9a-f]{64}")) && it.bytes in 0..FileOperations.MAX_ARCHIVE)
        }
    }
}

internal fun FileNamespace.evidence(parent: FileNamespace.Parent, name: String): FileEvidence {
    val stamp = stamp(parent, name)
    val digest = MessageDigest.getInstance("SHA-256")
    var size = 0L
    open(parent, name, stamp).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            size += n
            check(size <= FileOperations.MAX_ARCHIVE) { "文件大小超出限制" }
            digest.update(buffer, 0, n)
        }
    }
    check(stamp(parent, name) == stamp) { "FILE_NAMESPACE_CHANGED" }
    return FileEvidence(stamp, digest.digest().joinToString("") { "%02x".format(it) }, size)
}

internal fun FileNamespace.matches(parent: FileNamespace.Parent, name: String, evidence: FileEvidence): Boolean =
    runCatching { stamp(parent, name) == evidence.stamp && evidence(parent, name) == evidence }.getOrDefault(false)

internal data class BoundFile(val parent: FileNamespace.Parent, val name: String, val evidence: FileEvidence) {
    fun verify(namespace: FileNamespace) = check(namespace.matches(parent, name, evidence)) { "FILE_NAMESPACE_CHANGED" }
}

internal fun FileNamespace.rebind(directory: File, id: String): FileNamespace.Parent = bind(directory).also {
    check(id == it.id) { "FILE_NAMESPACE_CHANGED" }
}

internal fun FileNamespace.syncBoth(source: FileNamespace.Parent, target: FileNamespace.Parent) {
    sync(source)
    if (source != target) sync(target)
}

/** Create only checked private/managed directories; make their names durable before using them. */
internal fun FileNamespace.durableDirectory(directory: File): FileNamespace.Parent {
    if (Files.notExists(directory.toPath(), NOFOLLOW_LINKS)) {
        val parent = durableDirectory(checkNotNull(directory.parentFile))
        Files.createDirectory(directory.toPath())
        sync(parent)
    } else {
        // A prior create may have succeeded just before a failed parent sync.
        directory.parentFile?.let { sync(bind(it)) }
    }
    return bind(directory)
}

/** Record replacement is private metadata only; no live payload uses this writer. */
internal fun FileNamespace.writeDurableRecord(file: File, data: JsonObject, write: (File, JsonObject) -> Unit) {
    val parent = durableDirectory(file.parentFile)
    write(file, data)
    sync(parent)
}
