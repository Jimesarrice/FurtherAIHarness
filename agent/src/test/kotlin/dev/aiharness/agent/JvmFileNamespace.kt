package dev.aiharness.agent

import java.io.File
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.ByteBuffer
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.util.UUID

/** Synthetic test provider: deliberately does not claim production race or durability semantics. */
internal object JvmFileNamespace : FileNamespace {
    override fun requireAvailable() = Unit
    @Synchronized fun identity(file: File): String {
        val path = file.toPath()
        StorageFiles.attributes(path).fileKey()?.let { return it.toString() }
        // The Windows JVM supplies no fileKey; synthetic fixture inodes get an ADS marker.
        // NTFS can tunnel creationTime from a replaced name, so that is not identity here.
        val view = Files.getFileAttributeView(path, UserDefinedFileAttributeView::class.java, NOFOLLOW_LINKS)
        val key = "aiharness-fixture-id"
        if (key !in view.list()) view.write(key, ByteBuffer.wrap(UUID.randomUUID().toString().toByteArray()))
        val marker = ByteBuffer.allocate(view.size(key))
        view.read(key, marker)
        return marker.array().decodeToString()
    }

    override fun bind(directory: File): FileNamespace.Parent {
        check(directory.canonicalFile == directory && Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
        return FileNamespace.Parent(directory, identity(directory))
    }

    override fun sameMount(first: FileNamespace.Parent, second: FileNamespace.Parent): Boolean {
        check(bind(first.directory) == first && bind(second.directory) == second)
        return Files.getFileStore(first.directory.toPath()) == Files.getFileStore(second.directory.toPath())
    }

    override fun absent(parent: FileNamespace.Parent, name: String): Boolean {
        check(bind(parent.directory) == parent)
        return Files.notExists(parent.entry(name).toPath(), NOFOLLOW_LINKS).also { check(bind(parent.directory) == parent) }
    }

    override fun stamp(parent: FileNamespace.Parent, name: String): String {
        check(bind(parent.directory) == parent)
        val file = parent.entry(name)
        check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.canonicalFile == file)
        val id = identity(file)
        val attrs = StorageFiles.attributes(file.toPath())
        return "$id:${attrs.size()}:${attrs.lastModifiedTime()}"
    }

    override fun open(parent: FileNamespace.Parent, name: String, stamp: String): InputStream {
        check(stamp(parent, name) == stamp)
        return Files.newInputStream(parent.entry(name).toPath(), NOFOLLOW_LINKS)
    }

    override fun move(source: FileNamespace.Parent, name: String, stamp: String,
        target: FileNamespace.Parent, newName: String): FileNamespace.Outcome {
        if (runCatching { stamp(source, name) == stamp && bind(target.directory) == target }.getOrDefault(false).not()) {
            return FileNamespace.Outcome.NOT_MOVED
        }
        return try {
            Files.move(source.entry(name).toPath(), target.entry(newName).toPath())
            if (stamp(target, newName) == stamp) FileNamespace.Outcome.MOVED else FileNamespace.Outcome.UNCERTAIN
        } catch (_: FileAlreadyExistsException) {
            FileNamespace.Outcome.EXISTS
        }
    }

    override fun sync(parent: FileNamespace.Parent) { check(bind(parent.directory) == parent) }

    override fun remove(parent: FileNamespace.Parent, name: String, stamp: String) {
        check(stamp(parent, name) == stamp)
        Files.delete(parent.entry(name).toPath())
    }
}
