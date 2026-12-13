package dev.aiharness.feature.workspace

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.CancellationException

internal enum class WorkspaceDocumentFormat(val mime: String, val inline: Boolean) {
    PDF("application/pdf", true),
    DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document", true),
    XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", true),
    PPTX("application/vnd.openxmlformats-officedocument.presentationml.presentation", true),
    DOC("application/msword", false),
    XLS("application/vnd.ms-excel", false),
    PPT("application/vnd.ms-powerpoint", false),
}

internal fun workspaceDocumentFormat(file: File): WorkspaceDocumentFormat? =
    WorkspaceDocumentFormat.entries.firstOrNull { it.name.lowercase(java.util.Locale.ROOT) == file.extension.lowercase(java.util.Locale.ROOT) }

internal enum class PreviewFailure { UNAVAILABLE, CHANGED, LIMIT, INVALID, UNSUPPORTED, RESTRICTED }
internal class PreviewException(val reason: PreviewFailure) : IOException()

private data class FileRevision(val bytes: Long, val modified: FileTime, val key: Any?)

/**
 * Opens a validated source through a no-follow channel and parses only a private snapshot.
 * The snapshot is never the caller's source path, so later path replacement cannot redirect
 * ZipFile or PdfRenderer. Snapshot cleanup is best effort and cannot modify the source.
 */
internal class WorkspacePreviewSource(
    private val checkedFile: () -> File,
    private val checkpoint: () -> Unit,
) : AutoCloseable {
    internal constructor(checkedFile: () -> File) : this(checkedFile, {})
    private var baseline: FileRevision? = null
    private var snapshot: File? = null

    private fun current(): Pair<File, FileRevision> {
        try {
            val file = checkedFile()
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attrs.isRegularFile || !file.canRead()) throw IOException()
            return file to FileRevision(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey())
        } catch (_: IOException) {
            throw PreviewException(if (baseline == null) PreviewFailure.UNAVAILABLE else PreviewFailure.CHANGED)
        } catch (_: SecurityException) {
            throw PreviewException(if (baseline == null) PreviewFailure.UNAVAILABLE else PreviewFailure.CHANGED)
        }
    }

    @Synchronized
    fun open(maxBytes: Long): File {
        closeSnapshot()
        val (file, revision) = current()
        if (baseline != null && baseline != revision) throw PreviewException(PreviewFailure.CHANGED)
        if (revision.bytes > maxBytes) throw PreviewException(PreviewFailure.LIMIT)
        if (revision.bytes == 0L) throw PreviewException(PreviewFailure.INVALID)

        val candidate = try {
            Files.createTempFile("workspace-preview-", ".snapshot").toFile()
        } catch (_: IOException) {
            throw PreviewException(PreviewFailure.UNAVAILABLE)
        }
        var complete = false
        try {
            // NOFOLLOW_LINKS is applied to the actual open, not just the preflight stat.
            Files.newByteChannel(file.toPath(), StandardOpenOption.READ, NOFOLLOW_LINKS).use { input ->
                if (input.size() != revision.bytes) throw PreviewException(PreviewFailure.CHANGED)
                Files.newOutputStream(
                    candidate.toPath(),
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    NOFOLLOW_LINKS,
                ).use { output -> copyBounded(input, output, maxBytes) }
            }
            // Reject replacement during the copy before exposing the snapshot to a parser.
            if (current().second != revision) throw PreviewException(PreviewFailure.CHANGED)
            val snapshotAttrs = Files.readAttributes(
                candidate.toPath(),
                BasicFileAttributes::class.java,
                NOFOLLOW_LINKS,
            )
            if (!snapshotAttrs.isRegularFile || snapshotAttrs.size() > maxBytes) {
                throw PreviewException(PreviewFailure.LIMIT)
            }
            baseline = revision
            snapshot = candidate
            complete = true
            return candidate
        } catch (e: CancellationException) {
            throw e
        } catch (e: PreviewException) {
            throw e
        } catch (_: IOException) {
            throw PreviewException(if (baseline == null) PreviewFailure.UNAVAILABLE else PreviewFailure.CHANGED)
        } finally {
            if (!complete) candidate.delete()
        }
    }

    private fun copyBounded(input: java.nio.channels.ReadableByteChannel, output: OutputStream, maxBytes: Long) {
        val bytes = ByteBuffer.allocate(16 * 1024)
        var copied = 0L
        while (true) {
            checkpoint()
            bytes.clear()
            val read = input.read(bytes)
            if (read < 0) break
            if (read == 0) continue
            copied += read
            if (copied > maxBytes) throw PreviewException(PreviewFailure.LIMIT)
            output.write(bytes.array(), 0, read)
        }
    }

    @Synchronized
    fun verify() {
        if (baseline != null && current().second != baseline) throw PreviewException(PreviewFailure.CHANGED)
    }

    override fun close() {
        closeSnapshot()
    }

    private fun closeSnapshot() {
        val old = snapshot ?: return
        snapshot = null
        // Failure to delete an app-private temporary snapshot must not touch the source.
        old.delete()
    }
}

internal sealed interface WorkspacePreviewResult<out T> {
    data class Ready<T>(val value: T) : WorkspacePreviewResult<T>
    data class Failed(val reason: PreviewFailure) : WorkspacePreviewResult<Nothing>
}

internal inline fun <T> previewResult(block: () -> T): WorkspacePreviewResult<T> = try {
    WorkspacePreviewResult.Ready(block())
} catch (e: CancellationException) {
    throw e
} catch (e: PreviewException) {
    WorkspacePreviewResult.Failed(e.reason)
} catch (_: IOException) {
    WorkspacePreviewResult.Failed(PreviewFailure.INVALID)
} catch (_: SecurityException) {
    WorkspacePreviewResult.Failed(PreviewFailure.UNAVAILABLE)
}
