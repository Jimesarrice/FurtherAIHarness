package dev.aiharness.core.data.archive

import dev.aiharness.core.data.db.SessionArchiveEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

private const val VERSION = 1
private const val MAX_META = 32L * 1024 * 1024
private const val MAX_FILE = 512L * 1024 * 1024
private const val MAX_TOTAL = 2L * 1024 * 1024 * 1024
const val MAX_ARCHIVE_FILES = 4096
private val sessionName = Regex("[A-Za-z0-9_-]{1,100}")
private val zipName = Regex("[0-9a-f-]{36}\\.zip")
private val sha256 = Regex("[0-9a-f]{64}")
private val meetingFile = Regex("meeting\\.json|events\\.jsonl|transcript\\.md|(?:pending|audio)-[0-9]{14,19}-[0-9]+\\.wav")

@Serializable
data class ArchiveFileKey(val root: String, val name: String) {
    fun validate() {
        require(name.length in 1..255 && name !in setOf(".", "..") && name.none { it <= '\u001f' || it in "/\\:" })
        require(when (root) {
            "cache", "imported" -> true
            "generated" -> name.matches(Regex("[0-9a-f-]{36}\\.[a-z0-9]+"))
            "meeting" -> meetingFile.matches(name)
            else -> false
        }) { "未知的归档文件位置" }
    }
}

@Serializable
data class ArchiveDigest(val size: Long, val sha256: String) {
    internal fun validate(max: Long) = require(size in 0..max && dev.aiharness.core.data.archive.sha256.matches(sha256))
}

@Serializable
data class ArchivedFile(val key: ArchiveFileKey, val digest: ArchiveDigest)

@Serializable
private data class Manifest(val version: Int, val sessionId: String, val rows: ArchiveDigest, val files: List<ArchivedFile>) {
    fun validate() {
        require(version == VERSION && sessionName.matches(sessionId))
        rows.validate(MAX_META)
        require(files.size <= MAX_ARCHIVE_FILES && files.map { it.key }.toSet().size == files.size)
        files.forEach { it.key.validate(); it.digest.validate(MAX_FILE) }
        require(files.sumOf { it.digest.size } + rows.size <= MAX_TOTAL)
        if (files.any { it.key.root == "meeting" }) {
            val required = setOf("meeting.json", "events.jsonl", "transcript.md")
            require(files.filter { it.key.root == "meeting" }.map { it.key.name }.containsAll(required))
        }
    }
}

/** Private storage only. ZIP names are ordinal keys, never names of destination files. */
class SessionArchiveZip(private val root: File) {
    private val json = Json { encodeDefaults = true }

    fun publish(rows: SessionArchiveRows, sources: Map<ArchiveFileKey, File>, now: Long, checkActive: () -> Unit = {}): SessionArchiveEntity {
        require(sessionName.matches(rows.session.id) && sources.size <= MAX_ARCHIVE_FILES)
        val archivedRows = rows.forArchive()
        archivedRows.validate(rows.session.id, sources.keys.any { it.root == "meeting" })
        val directory = directory()
        val name = UUID.randomUUID().toString() + ".zip"
        val final = path(name)
        val bytes = json.encodeToString(SessionArchiveRows.serializer(), archivedRows).toByteArray(Charsets.UTF_8)
        require(bytes.size.toLong() <= MAX_META)
        val temp = Files.createTempFile(directory, ".publish-", ".tmp")
        try {
            FileOutputStream(temp.toFile()).use { raw ->
                ZipOutputStream(raw).use { zip ->
                    fun entry(name: String, input: InputStream, limit: Long): ArchiveDigest {
                        zip.putNextEntry(ZipEntry(name))
                        return transfer(input, zip, limit, checkActive).also { zip.closeEntry() }
                    }
                    val rowsDigest = entry("rows.json", bytes.inputStream(), MAX_META)
                    var budget = MAX_TOTAL - rowsDigest.size
                    val files = sources.entries.mapIndexed { index, (key, file) ->
                        key.validate()
                        val digest = stableFile(file, minOf(MAX_FILE, budget)) { input, max -> entry("files/$index", input, max) }
                        budget -= digest.size
                        ArchivedFile(key, digest)
                    }
                    val manifest = Manifest(VERSION, rows.session.id, rowsDigest, files).also { it.validate() }
                    entry("manifest.json", json.encodeToString(Manifest.serializer(), manifest).byteInputStream(), MAX_META)
                    zip.finish()
                    zip.flush()
                    raw.fd.sync()
                }
            }
            val index = digest(temp.toFile(), MAX_TOTAL + MAX_META * 3, checkActive).let {
                SessionArchiveEntity(rows.session.id, rows.session.title, now, name, VERSION, it.size, it.sha256)
            }
            val verified = read(temp, index, null, checkActive)
            check(verified.first == archivedRows && verified.second.map { it.key }.toSet() == sources.keys)
            checkActive()
            check(Files.notExists(final, NOFOLLOW_LINKS))
            // The final UUID is generated here in a private directory; no replacement fallback.
            Files.move(temp, final, ATOMIC_MOVE)
            syncDirectory(directory)
            return index
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    fun verify(index: SessionArchiveEntity, checkActive: () -> Unit = {}): List<ArchivedFile> =
        read(path(index.fileName), index, null, checkActive).second

    fun stage(index: SessionArchiveEntity, checkActive: () -> Unit = {}): Staged {
        val stage = Files.createTempDirectory(directory(), ".restore-${indexName(index.fileName)}-")
        try {
            val (rows, files) = read(path(index.fileName), index, stage, checkActive)
            return Staged(stage, rows, files)
        } catch (e: Throwable) {
            runCatching { removeStage(stage) }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }

    /** A private stage holds ownership evidence (hard links) until Room resolves the operation.
     * On interruption a retry only reclaims private entries, and reuses equal installed bytes.
     */
    class Staged internal constructor(
        private val directory: Path,
        val rows: SessionArchiveRows,
        val files: List<ArchivedFile>,
    ) : AutoCloseable {
        val hasMeeting = files.any { it.key.root == "meeting" }
        private val installed = mutableListOf<Triple<Path, Path, ArchiveDigest>>()

        fun file(entry: ArchivedFile): File = directory.resolve(files.indexOf(entry).also { require(it >= 0) }.toString()).toFile()

        fun install(entry: ArchivedFile, target: File, checkActive: () -> Unit = {}) {
            install(file(entry), entry.digest, target, checkActive)
        }

        fun installMarker(bytes: ByteArray, target: File, checkActive: () -> Unit = {}) {
            val marker = directory.resolve("marker").toFile()
            FileOutputStream(marker).use { it.write(bytes); it.fd.sync() }
            install(marker, digest(marker, MAX_META, checkActive), target, checkActive)
        }

        private fun install(source: File, expected: ArchiveDigest, target: File, checkActive: () -> Unit) {
            check(target.canonicalFile == target && !Files.isSymbolicLink(target.toPath()))
            val destination = target.toPath()
            if (Files.notExists(destination, NOFOLLOW_LINKS)) {
                ensureDirectory(destination.parent)
                check(target.canonicalFile == target)
                checkActive()
                try {
                    // Unlike ATOMIC_MOVE, a hard link will never replace an existing destination.
                    Files.createLink(destination, source.toPath())
                    installed += Triple(destination, source.toPath(), expected)
                    syncDirectory(destination.parent)
                    return
                } catch (_: java.nio.file.FileAlreadyExistsException) {
                    // A concurrent creation is reusable only if it has the archived bytes.
                }
            }
            check(digest(target, expected.size, checkActive) == expected) { "目标已有不同文件内容，未覆盖" }
        }

        fun rollback() {
            // Never remove reused or substituted originals, including same-byte replacements.
            installed.asReversed().forEach { (target, witness, expected) ->
                runCatching {
                    if (Files.isRegularFile(target, NOFOLLOW_LINKS) && target.toFile().canonicalFile == target.toFile() &&
                        Files.isSameFile(target, witness) && digest(target.toFile(), expected.size) == expected) {
                        Files.deleteIfExists(target)
                    }
                }
            }
        }

        override fun close() = removeStage(directory)
    }

    /** Leftover stages hold only private numbered files. No destination is targeted here. */
    fun reclaimStages(index: SessionArchiveEntity) {
        val prefix = ".restore-${indexName(index.fileName)}-"
        Files.newDirectoryStream(directory()).use { paths ->
            paths.filter { it.fileName.toString().startsWith(prefix) }.forEach { runCatching { removeStage(it) } }
        }
    }

    fun removeZip(index: SessionArchiveEntity) {
        val path = path(index.fileName)
        if (Files.notExists(path, NOFOLLOW_LINKS)) return
        check(digest(path.toFile(), index.sizeBytes) == ArchiveDigest(index.sizeBytes, index.sha256))
        Files.delete(path)
    }

    private fun read(path: Path, index: SessionArchiveEntity, stage: Path?, checkActive: () -> Unit): Pair<SessionArchiveRows, List<ArchivedFile>> {
        require(index.formatVersion == VERSION && sessionName.matches(index.sessionId))
        val expected = ArchiveDigest(index.sizeBytes, index.sha256).also { it.validate(MAX_TOTAL + MAX_META * 3) }
        check(digest(path.toFile(), expected.size, checkActive) == expected) { "归档 ZIP 指纹不匹配" }
        val result = ZipFile(path.toFile()).use { zip ->
            val entries = linkedMapOf<String, ZipEntry>()
            val iterator = zip.entries()
            while (iterator.hasMoreElements()) {
                val entry = iterator.nextElement()
                require(entries.size < MAX_ARCHIVE_FILES + 2 && !entry.isDirectory && entries.put(entry.name, entry) == null)
            }
            fun consume(name: String, max: Long, out: OutputStream?): ArchiveDigest {
                val entry = requireNotNull(entries.remove(name))
                require(entry.size in 0..max)
                return zip.getInputStream(entry).use { transfer(it, out, entry.size, checkActive) }
                    .also { require(it.size == entry.size) }
            }
            fun bytes(name: String, max: Long, digest: ArchiveDigest? = null): String {
                val out = java.io.ByteArrayOutputStream()
                val actual = consume(name, max, out)
                check(digest == null || actual == digest)
                return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString()
            }
            val manifest = json.decodeFromString(Manifest.serializer(), bytes("manifest.json", MAX_META)).also { it.validate() }
            require(manifest.sessionId == index.sessionId)
            val rows = json.decodeFromString(SessionArchiveRows.serializer(), bytes("rows.json", manifest.rows.size, manifest.rows))
            require(rows.session.title == index.title)
            rows.validate(index.sessionId, manifest.files.any { it.key.root == "meeting" })
            require(entries.size == manifest.files.size)
            manifest.files.forEachIndexed { i, file ->
                val got = if (stage == null) consume("files/$i", file.digest.size, null)
                else FileOutputStream(stage.resolve(i.toString()).toFile()).use {
                    consume("files/$i", file.digest.size, it).also { _ -> it.fd.sync() }
                }
                check(got == file.digest) { "归档条目指纹不匹配" }
            }
            rows to manifest.files
        }
        check(digest(path.toFile(), expected.size, checkActive) == expected)
        return result
    }

    private fun directory(): Path = root.toPath().also {
        check(root.isAbsolute && root.canonicalFile == root)
        ensureDirectory(it)
        check(!Files.isSymbolicLink(it) && Files.isDirectory(it, NOFOLLOW_LINKS))
    }

    private fun path(name: String): Path = directory().resolve(indexName(name)).also {
        check(it.toFile().canonicalFile == it.toFile() && !Files.isSymbolicLink(it))
    }

    private fun indexName(name: String): String = name.also { require(zipName.matches(it)) }

    companion object {
        fun digest(file: File, max: Long = MAX_FILE, checkActive: () -> Unit = {}): ArchiveDigest =
            stableFile(file, max) { input, limit -> transfer(input, null, limit, checkActive) }

        private fun stableFile(file: File, max: Long, consume: (InputStream, Long) -> ArchiveDigest): ArchiveDigest {
            val path = file.toPath()
            check(file.isAbsolute && file.canonicalFile == file)
            val before = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(before.isRegularFile && before.size() in 0..max) { "归档文件缺失、不可读或超过大小限制" }
            val digest = Files.newInputStream(path, NOFOLLOW_LINKS).use { consume(it, before.size()) }
            val after = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(file.canonicalFile == file && after.isRegularFile && after.size() == before.size() && digest.size == before.size() &&
                after.fileKey() == before.fileKey() && after.lastModifiedTime() == before.lastModifiedTime()) { "读取中源文件发生变化" }
            return digest
        }

        private fun transfer(input: InputStream, output: OutputStream?, limit: Long, checkActive: () -> Unit): ArchiveDigest {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var size = 0L
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count == -1) break
                size += count
                check(size <= limit) { "归档条目超过声明大小或限额" }
                digest.update(buffer, 0, count)
                output?.write(buffer, 0, count)
            }
            return ArchiveDigest(size, digest.digest().joinToString("") { "%02x".format(it) })
        }

        private fun removeStage(dir: Path) {
            check(Files.isDirectory(dir, NOFOLLOW_LINKS))
            Files.newDirectoryStream(dir).use { entries -> entries.forEach {
                require(it.fileName.toString().matches(Regex("[0-9]{1,4}|marker")) && !Files.isDirectory(it, NOFOLLOW_LINKS))
                Files.deleteIfExists(it)
            } }
            Files.deleteIfExists(dir)
        }

        private fun ensureDirectory(path: Path) {
            val missing = mutableListOf<Path>()
            var cursor: Path? = path
            while (cursor != null && Files.notExists(cursor, NOFOLLOW_LINKS)) {
                missing.add(cursor)
                cursor = cursor.parent
            }
            check(cursor != null && Files.isDirectory(cursor, NOFOLLOW_LINKS) && path.toFile().canonicalFile == path.toFile())
            Files.createDirectories(path)
            for (created in missing.asReversed()) syncDirectory(created.parent)
        }

        private fun syncDirectory(path: Path) {
            // Some hosts (notably Windows JVM fixtures) do not support directory fsync.
            if (File.separatorChar != '\\') java.nio.channels.FileChannel.open(path).use { it.force(true) }
        }
    }
}
