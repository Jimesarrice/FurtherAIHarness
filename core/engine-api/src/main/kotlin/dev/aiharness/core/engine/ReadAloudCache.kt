package dev.aiharness.core.engine

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/** The only writer/remover for this app-private cache directory. Legacy loose cache files are not owned. */
class ReadAloudCache internal constructor(
    private val cacheDir: File,
    private val identity: (Path, BasicFileAttributes) -> Any?,
    private val beforeStage: (Path) -> Unit,
) {
    constructor(cacheDir: File) : this(cacheDir, { _, attributes -> attributes.fileKey() }, {})

    enum class Source(internal val prefix: String) { CHAT("chat-tts-"), MEETING("meeting-tts-") }

    @ConsistentCopyVisibility
    data class Identity internal constructor(internal val key: Any, internal val created: FileTime,
        val modified: FileTime, val bytes: Long)

    @ConsistentCopyVisibility
    data class Entry internal constructor(val name: String, internal val identity: Identity) {
        val bytes get() = identity.bytes
        val modified get() = identity.modified
    }

    class Lease internal constructor(val file: File, private val recycle: () -> Unit) : AutoCloseable {
        override fun close() = recycle()
    }

    class Preview internal constructor(internal val owner: ReadAloudCache, internal val root: Path,
        internal val rootKey: Any?, val entries: List<Entry>) {
        internal var used = false
        val bytes get() = entries.sumOf { it.bytes }
    }

    data class Result(val deleted: Int, val bytes: Long, val failed: Int)

    fun create(source: Source, extension: String, bytes: ByteArray): Lease = synchronized(lock) {
        require(extension in setOf("wav", "mp3"))
        val root = root()
        if (attributesOrNull(root) == null) Files.createDirectory(root)
        val directoryKey = directoryKey(root)
        if (directoryKey != null) runCatching { recoverInterrupted(root, directoryKey) }
        val file = Files.createTempFile(root, source.prefix, ".$extension")
        active.add(file)
        var initial: Entry? = null
        fun sameCreatedFile(current: Entry): Boolean = initial?.identity?.let {
            current.identity.key == it.key && current.identity.created == it.created
        } == true
        val completed = try {
            initial = entry(file)
            Files.write(file, bytes, TRUNCATE_EXISTING)
            entry(file)?.takeIf(::sameCreatedFile)
        } catch (failure: Exception) {
            active.remove(file)
            if (initial != null) runCatching {
                entry(file)?.takeIf(::sameCreatedFile)?.let { remove(root, directoryKey, it) }
            }
            throw failure
        }
        Lease(file.toFile()) {
            synchronized(lock) {
                if (active.remove(file) && completed != null) remove(root, directoryKey, completed)
            }
        }
    }

    fun preview(now: Long = System.currentTimeMillis(), minimumAge: Long = 24 * 60 * 60 * 1000L): Preview = synchronized(lock) {
        val root = root()
        val key = if (attributesOrNull(root) == null) null else directoryKey(root)
        val rows = if (key == null) emptyList() else Files.newDirectoryStream(root).use { stream ->
            stream.asSequence().filter { it !in active && NAME.matches(it.fileName.toString()) }
                .mapNotNull(::entry).filter { it.modified.toMillis() <= now - minimumAge }
                .sortedWith(compareByDescending<Entry> { it.bytes }.thenBy { it.name }).toList()
        }
        Preview(this, root, key, java.util.Collections.unmodifiableList(rows))
    }

    fun select(preview: Preview, entry: Entry): Preview = synchronized(lock) {
        require(preview.owner === this && !preview.used && entry in preview.entries)
        Preview(this, preview.root, preview.rootKey, listOf(entry))
    }

    fun clear(preview: Preview): Result = synchronized(lock) {
        require(preview.owner === this && !preview.used)
        preview.used = true
        if (preview.entries.isEmpty()) return@synchronized Result(0, 0, 0)
        val root = preview.root
        check(sameDirectory(root, preview.rootKey) && preview.entries.all {
            val path = root.resolve(it.name)
            path !in active && entry(path) == it
        }) { "CACHE_SNAPSHOT_CHANGED" }
        var deleted = 0
        var bytes = 0L
        for (entry in preview.entries) if (remove(root, preview.rootKey, entry)) {
            deleted++
            bytes += entry.bytes
        }
        Result(deleted, bytes, preview.entries.size - deleted)
    }

    private fun remove(root: Path, rootKey: Any?, expected: Entry): Boolean = runCatching {
        val file = root.resolve(expected.name)
        if (file in active || !sameDirectory(root, rootKey) || entry(file) != expected) return false
        val journal = journal(root)
        if (attributesOrNull(journal) == null) Files.createDirectory(journal)
        check(directoryKey(journal) != null)
        val holding = Files.createTempDirectory(journal, "op-")
        val record = holding.resolve(RECORD)
        val moved = holding.resolve(expected.name)
        try {
            java.io.FileOutputStream(record.toFile()).use { out ->
                out.write("${expected.name}\n${stamp(rootKey, expected)}".toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            beforeStage(file)
            if (!sameDirectory(root, rootKey)) return false
            Files.move(file, moved, ATOMIC_MOVE)
            val actual = entry(moved)
            if (actual != expected) {
                if (actual != null) runCatching { rollback(root, rootKey, moved, actual) }
                return false
            }
            try { Files.delete(moved) }
            catch (failure: Exception) {
                runCatching { rollback(root, rootKey, moved, expected) }
                throw failure
            }
            true
        } finally {
            if (Files.notExists(moved, NOFOLLOW_LINKS)) finishRetirement(holding)
        }
    }.getOrDefault(false)

    private fun journal(root: Path) = root.resolve(".retirement-journal")

    /** Retry exact recorded rollbacks, never purge an interrupted or unbound stage. */
    internal fun recoverInterrupted() = synchronized(lock) {
        val root = root()
        val key = directoryKey(root) ?: return@synchronized
        recoverInterrupted(root, key)
    }

    private fun recoverInterrupted(root: Path, key: Any) {
        val journal = journal(root)
        if (directoryKey(journal) == null) return
        Files.newDirectoryStream(journal).use { stream ->
            for (holding in stream.asSequence().take(128)) runCatching {
                if (directoryKey(holding) == null) return@runCatching
                val record = holding.resolve(RECORD)
                val attrs = attributesOrNull(record) ?: return@runCatching
                if (!attrs.isRegularFile || attrs.size() !in 1..512) return@runCatching
                val manifest = Files.newInputStream(record, NOFOLLOW_LINKS).bufferedReader().use { it.readLines() }
                val name = manifest.firstOrNull()?.takeIf { NAME.matches(it) } ?: return@runCatching
                if (manifest.size != 2) return@runCatching
                val moved = holding.resolve(name)
                val actual = entry(moved) ?: return@runCatching
                if (stamp(key, actual) != manifest[1]) return@runCatching
                rollback(root, key, moved, actual)
                finishRetirement(holding)
            }
        }
    }

    private fun stamp(rootKey: Any?, entry: Entry): String {
        val id = entry.identity
        val fields = listOf(rootKey, entry.name, id.key, id.created, id.modified, id.bytes)
        val text = fields.joinToString(":") { "${it.toString().length}:$it" }
        return java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun rollback(root: Path, rootKey: Any?, moved: Path, expected: Entry) {
        val file = root.resolve(expected.name)
        check(sameDirectory(root, rootKey) && file !in active && entry(moved) == expected)
        if (Files.notExists(file, NOFOLLOW_LINKS)) Files.createLink(file, moved)
        check(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.isSameFile(file, moved))
        check(entry(moved) == expected)
        Files.delete(moved)
    }

    private fun finishRetirement(holding: Path) {
        runCatching { Files.deleteIfExists(holding.resolve(RECORD)) }
        runCatching { Files.delete(holding) }
    }

    private fun root(): Path = cacheDir.canonicalFile.toPath().resolve(DIRECTORY)
    private fun directoryKey(path: Path): Any? {
        val attrs = attributesOrNull(path) ?: return null
        check(attrs.isDirectory && path.toRealPath() == path) { "CACHE_ROOT_UNAVAILABLE" }
        return identity(path, attrs)
    }
    private fun sameDirectory(path: Path, key: Any?): Boolean = key != null &&
        runCatching { directoryKey(path) == key }.getOrDefault(false)

    private fun entry(path: Path): Entry? {
        val attrs = attributesOrNull(path)?.takeIf { it.isRegularFile } ?: return null
        val key = identity(path, attrs) ?: return null
        return Entry(path.fileName.toString(), Identity(key, attrs.creationTime(), attrs.lastModifiedTime(), attrs.size()))
    }

    private fun attributesOrNull(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) { null }

    companion object {
        const val DIRECTORY = "read-aloud-v2"
        private const val RECORD = "record"
        private val lock = Any()
        private val active = mutableSetOf<Path>()
        private val NAME = Regex("(?:chat|meeting)-tts-[0-9]+\\.(?:wav|mp3)")
    }
}
