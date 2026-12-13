package dev.aiharness.device

import dev.aiharness.agent.TrashConfirmation
import dev.aiharness.agent.TrashTree
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.util.Collections

/** The APK and video stores share .aih-trash but never share a cleanup selection. */
internal object ProjectTrash {
    enum class Kind(val marker: String, val purgeMarker: String) {
        APK("project.json", ".aih-purging-apk"), VIDEO("video-project.json", ".aih-purging-video")
    }
    private val tokenPattern = Regex("([a-z][a-z0-9_-]{0,47})--[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val videoId = Regex("video-[a-f0-9]{16}")
    fun projectName(token: String): String? = tokenPattern.matchEntire(token)?.groupValues?.get(1)

    fun matches(dir: File, kind: Kind): Boolean {
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) || dir.canonicalFile != dir.absoluteFile) return false
        val marker = File(dir, kind.marker).toPath()
        val purge = File(dir, kind.purgeMarker).toPath()
        val other = Kind.entries.first { it != kind }
        return Files.notExists(File(dir, other.marker).toPath(), NOFOLLOW_LINKS) &&
            Files.notExists(File(dir, other.purgeMarker).toPath(), NOFOLLOW_LINKS) &&
            (Files.isRegularFile(marker, NOFOLLOW_LINKS) || Files.notExists(marker, NOFOLLOW_LINKS)) &&
            (Files.isRegularFile(purge, NOFOLLOW_LINKS) || Files.notExists(purge, NOFOLLOW_LINKS)) &&
            (Files.isRegularFile(marker, NOFOLLOW_LINKS) || Files.isRegularFile(purge, NOFOLLOW_LINKS))
    }

    fun restorable(dir: File, kind: Kind) = matches(dir, kind) &&
        Files.isRegularFile(File(dir, kind.marker).toPath(), NOFOLLOW_LINKS) &&
        Files.notExists(File(dir, kind.purgeMarker).toPath(), NOFOLLOW_LINKS)

    data class Root(val path: File, val generation: Long, val identity: String?)
    data class Location(val root: Root, val directory: File, val identity: String?)
    data class Entry(val location: Location, val kind: Kind, val token: String, val title: String, val deletedAt: Long,
                     val canRestore: Boolean = true)
    class Preview internal constructor(val entries: List<Entry>, internal val fingerprints: Map<String, String>,
                                       val isPartition: Boolean, internal val issuedAt: Long) {
        private var used = false
        fun claim() {
            check(!used) { "TRASH_SNAPSHOT_CHANGED" }
            used = true
        }
    }
    data class Result(val deleted: Int, val failures: List<Entry>)

    fun entries(location: Location, kind: Kind, videoTitle: (File) -> String): List<Entry> {
        val directory = location.directory
        if (Files.notExists(directory.toPath(), NOFOLLOW_LINKS)) return emptyList()
        val children = directory.listFiles() ?: error("PROJECT_TRASH_UNREADABLE")
        return children.mapNotNull { dir ->
            val name = projectName(dir.name) ?: return@mapNotNull null
            if ((kind == Kind.VIDEO && !videoId.matches(name)) || !matches(dir, kind)) return@mapNotNull null
            val title = if (kind == Kind.VIDEO) videoTitle(dir).ifBlank { name } else name
            Entry(location, kind, dir.name, title, dir.lastModified(), canRestore = restorable(dir, kind))
        }.sortedWith(compareByDescending<Entry> { it.deletedAt }.thenBy { it.token })
    }

    fun identity(directory: File): String? {
        if (Files.notExists(directory.toPath(), NOFOLLOW_LINKS)) return null
        require(directory.canonicalFile == directory.absoluteFile) { "PROJECT_TRASH_UNSAFE_PATH" }
        val attrs = Files.readAttributes(directory.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(attrs.isDirectory) { "PROJECT_TRASH_UNSAFE_PATH" }
        return attrs.fileKey()?.toString()
    }

    fun preview(entries: List<Entry>, isPartition: Boolean, clock: () -> Long = System::nanoTime): Preview {
        check(entries.isNotEmpty() && (isPartition || entries.size == 1)) { "TRASH_SNAPSHOT_CHANGED" }
        return Preview(Collections.unmodifiableList(entries.toList()), entries.associate { entry ->
            entry.token to capture(entry).fingerprint
        }, isPartition, clock())
    }

    /** Called under workspace.mutex (and the studio idle gate for video). */
    fun purge(preview: Preview, current: List<Entry>, clock: () -> Long = System::nanoTime,
              location: () -> Location): Result {
        TrashConfirmation.requireFresh(preview.issuedAt, clock())
        check(current == preview.entries) { "TRASH_SNAPSHOT_CHANGED" }
        val trees = current.associateWith(::capture)
        check(trees.all { (entry, tree) -> preview.fingerprints[entry.token] == tree.fingerprint }) { "TRASH_SNAPSHOT_CHANGED" }
        TrashConfirmation.requireFresh(preview.issuedAt, clock())
        // Even a failed attempt with an unchanged remainder requires a new confirmation.
        preview.claim()
        val failures = mutableListOf<Entry>()
        for ((entry, tree) in trees) {
            try {
                check(entry.location == location() && matches(File(entry.location.directory, entry.token), entry.kind)) {
                    "TRASH_SNAPSHOT_CHANGED"
                }
                val kind = entry.kind
                tree.markForDeletion(kind.purgeMarker, kind.marker)
                    .delete(keepUntilLast = listOf(kind.marker, kind.purgeMarker))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                failures += entry
            }
        }
        return Result(current.size - failures.size, failures)
    }

    private fun capture(entry: Entry): TrashTree {
        val dir = File(entry.location.directory, entry.token)
        require(projectName(entry.token) != null && matches(dir, entry.kind)) { "PROJECT_TRASH_TYPE_MISMATCH" }
        return TrashTree.capture(dir)
    }
}
