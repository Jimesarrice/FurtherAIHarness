package dev.aiharness.device

import android.os.ParcelFileDescriptor
import dev.aiharness.agent.FileNamespace
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import java.io.File
import java.io.IOException

internal fun androidFileOperations(fs: SafeFileSystem) = FileOperations(fs, AndroidFileNamespace)

/** Standalone storage JNI: loading it never initializes an inference runtime. */
internal object AndroidFileNamespace : FileNamespace {
    private val available by lazy {
        try {
            System.loadLibrary("aih_file_namespace")
            nativeAvailable()
        } catch (_: LinkageError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
    override fun requireAvailable() {
        if (!available) throw UnsupportedOperationException("FILE_NAMESPACE_UNAVAILABLE")
    }

    override fun bind(directory: File): FileNamespace.Parent {
        requireAvailable()
        check(directory.isAbsolute && directory.canonicalFile == directory) { "FILE_NAMESPACE_CHANGED" }
        return FileNamespace.Parent(directory, nativeParent(directory.path.utf8()) ?: changed())
    }

    override fun sameMount(first: FileNamespace.Parent, second: FileNamespace.Parent): Boolean =
        nativeSameMount(first.path(), first.id.utf8(), second.path(), second.id.utf8())

    override fun absent(parent: FileNamespace.Parent, name: String): Boolean = when (
        nativeAbsent(parent.path(), parent.id.utf8(), name.utf8())
    ) {
        0 -> false
        1 -> true
        else -> changed()
    }

    override fun stamp(parent: FileNamespace.Parent, name: String): String =
        nativeStamp(parent.path(), parent.id.utf8(), name.utf8()) ?: changed()

    override fun open(parent: FileNamespace.Parent, name: String, stamp: String): ParcelFileDescriptor.AutoCloseInputStream {
        val fd = nativeOpen(parent.path(), parent.id.utf8(), name.utf8(), stamp.utf8())
        if (fd < 0) changed()
        return ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.adoptFd(fd))
    }

    override fun move(source: FileNamespace.Parent, name: String, stamp: String,
        target: FileNamespace.Parent, newName: String): FileNamespace.Outcome = when (
        nativeMove(source.path(), source.id.utf8(), name.utf8(), stamp.utf8(), target.path(), target.id.utf8(), newName.utf8())
    ) {
        0 -> FileNamespace.Outcome.MOVED
        1 -> FileNamespace.Outcome.EXISTS
        2 -> FileNamespace.Outcome.NOT_MOVED
        else -> FileNamespace.Outcome.UNCERTAIN
    }

    override fun sync(parent: FileNamespace.Parent) {
        if (!nativeSync(parent.path(), parent.id.utf8())) throw IOException("FILE_NAMESPACE_SYNC_FAILED")
    }

    override fun remove(parent: FileNamespace.Parent, name: String, stamp: String) {
        if (!nativeRemove(parent.path(), parent.id.utf8(), name.utf8(), stamp.utf8())) changed()
    }

    private fun String.utf8() = toByteArray(Charsets.UTF_8)
    private fun FileNamespace.Parent.path(): ByteArray {
        requireAvailable()
        return directory.path.utf8()
    }
    private fun changed(): Nothing = throw IOException("FILE_NAMESPACE_CHANGED")
    private external fun nativeAvailable(): Boolean
    private external fun nativeParent(path: ByteArray): String?
    private external fun nativeSameMount(path: ByteArray, id: ByteArray, other: ByteArray, otherId: ByteArray): Boolean
    private external fun nativeAbsent(path: ByteArray, id: ByteArray, name: ByteArray): Int
    private external fun nativeStamp(path: ByteArray, id: ByteArray, name: ByteArray): String?
    private external fun nativeOpen(path: ByteArray, id: ByteArray, name: ByteArray, stamp: ByteArray): Int
    private external fun nativeMove(path: ByteArray, id: ByteArray, name: ByteArray, stamp: ByteArray,
        target: ByteArray, targetId: ByteArray, newName: ByteArray): Int
    private external fun nativeSync(path: ByteArray, id: ByteArray): Boolean
    private external fun nativeRemove(path: ByteArray, id: ByteArray, name: ByteArray, stamp: ByteArray): Boolean
}
