package dev.aiharness.agent

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** A manifest of one already-authorized backup, never of the trash container itself. */
class TrashTree private constructor(private val root: Path, private val nodes: List<Node>) {
    private data class Node(val path: Path, val directory: Boolean, val identity: String?, val size: Long,
                            val modified: String, val created: String, val hash: String?)

    val bytes: Long get() = nodes.sumOf { if (it.directory) 0L else it.size }
    val fingerprint: String by lazy {
        val digest = MessageDigest.getInstance("SHA-256")
        for (node in nodes) for (field in listOf(root.relativize(node.path).toString(), node.directory.toString(),
            node.identity.orEmpty(), node.size.toString(), node.modified, node.created, node.hash.orEmpty())) {
            digest.update(field.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun copyFileTo(target: File) {
        val node = nodes.single()
        check(!node.directory && node.hash != null)
        requireUnchanged(node)
        Files.newInputStream(root, NOFOLLOW_LINKS).use { Files.copy(it, target.toPath()) }
        FileChannel.open(target.toPath(), java.nio.file.StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { it.force(true) }
        check(node.hash == FileOperations.hash(target)) { "TRASH_SNAPSHOT_CHANGED" }
    }

    /** Copy exactly this validated manifest into an empty, private staging directory. */
    internal fun copyDirectoryTo(directory: File) {
        check(nodes.firstOrNull()?.directory == true)
        for (node in nodes) {
            requireUnchanged(node)
            if (node.path == root) continue
            val target = directory.toPath().resolve(root.relativize(node.path))
            if (node.directory) Files.createDirectory(target)
            else {
                Files.newInputStream(node.path, NOFOLLOW_LINKS).use { Files.copy(it, target) }
                FileChannel.open(target, java.nio.file.StandardOpenOption.WRITE).use { it.force(true) }
                check(node.hash == FileOperations.hash(target.toFile())) { "TRASH_SNAPSHOT_CHANGED" }
            }
        }
    }

    /** Add only our reserved marker to the reviewed manifest; never capture new data for deletion. */
    fun markForDeletion(marker: String, originalType: String): TrashTree {
        require(marker != originalType && listOf(marker, originalType).all { it.isNotBlank() && '/' !in it && '\\' !in it && it !in setOf(".", "..") })
        val markerPath = root.resolve(marker)
        val existing = nodes.singleOrNull { it.path == markerPath }
        requireUnchanged(nodes.first())
        if (existing != null) {
            check(!existing.directory)
            requireUnchanged(existing)
            FileChannel.open(markerPath, java.nio.file.StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { it.force(true) }
            return this
        }
        val original = nodes.single { it.path == root.resolve(originalType) }
        check(!original.directory)
        requireUnchanged(original)
        // CREATE_NEW never replaces an unreviewed path. Presence (even after a failed force) fences restore.
        FileChannel.open(markerPath, java.nio.file.StandardOpenOption.CREATE_NEW,
            java.nio.file.StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { it.force(true) }
        return TrashTree(root, nodes + inspect(markerPath, hash = true))
    }

    /** Non-recursive deletes of exact manifest paths; a new child can block rmdir but isn't deleted. */
    fun delete(keepUntilLast: List<String> = emptyList()) {
        val late = keepUntilLast.map(root::resolve)
        val lateNodes = late.mapNotNull { path -> nodes.singleOrNull { it.path == path } }
        for (node in nodes.asReversed().filter { it.path != root && it.path !in late }) {
            requireUnchanged(node)
            Files.delete(node.path)
        }
        for ((index, node) in lateNodes.withIndex()) {
            requireUnchanged(node)
            // Keep enough type information to re-preview remnants if new children block cleanup.
            val remaining = lateNodes.drop(index).map { it.path }.toSet()
            Files.newDirectoryStream(root).use { children ->
                check(children.all { it in remaining }) { "TRASH_SNAPSHOT_CHANGED" }
            }
            Files.delete(node.path)
        }
        nodes.firstOrNull()?.let { requireUnchanged(it); Files.delete(root) }
    }

    private fun requireUnchanged(node: Node) {
        val current = inspect(node.path, node.hash != null)
        check(current.directory == node.directory && current.identity == node.identity &&
            (node.directory || current.created == node.created && current.size == node.size &&
                current.modified == node.modified && current.hash == node.hash)) { "TRASH_SNAPSHOT_CHANGED" }
    }

    companion object {
        private fun inspect(path: Path, hash: Boolean): Node {
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            require((attrs.isDirectory || attrs.isRegularFile) && path.toFile().canonicalFile == path.toFile()) {
                "TRASH_UNSAFE_PATH"
            }
            val content = if (hash && attrs.isRegularFile) {
                val digest = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            } else null
            return Node(path, attrs.isDirectory, attrs.fileKey()?.toString(), attrs.size(),
                attrs.lastModifiedTime().toString(), attrs.creationTime().toString(), content)
        }

        fun capture(file: File, hashContents: Boolean = true, allowMissing: Boolean = false): TrashTree {
            val root = file.absoluteFile.toPath()
            val nodes = mutableListOf<Node>()
            val pending = ArrayDeque<Path>()
            pending.add(root)
            while (pending.isNotEmpty()) {
                val path = pending.removeLast()
                val node = try { inspect(path, hashContents) } catch (e: NoSuchFileException) {
                    if (path == root && allowMissing) break else throw e
                }
                nodes += node
                if (node.directory) {
                    Files.newDirectoryStream(path).use { children ->
                        children.sortedByDescending { it.fileName.toString() }.forEach(pending::addLast)
                    }
                }
            }
            return TrashTree(root, nodes)
        }
    }
}
