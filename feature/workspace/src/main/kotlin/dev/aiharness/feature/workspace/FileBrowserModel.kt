package dev.aiharness.feature.workspace

import dev.aiharness.core.engine.ManagedWorkspacePaths
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

internal const val MAX_EDIT_BYTES = 1024 * 1024
internal enum class BrowserFileKind { FOLDER, IMAGE, PDF, OFFICE, TEXT, OTHER }
internal enum class FileNameProblem { INVALID, EXISTS }

internal data class BrowserEntry(
    val name: String,
    val relativePath: String,
    val kind: BrowserFileKind,
    val size: Long,
    val modifiedAt: Long,
) {
    val isFolder: Boolean get() = kind == BrowserFileKind.FOLDER
}

internal fun fileKind(file: File): BrowserFileKind = when (file.extension.lowercase(Locale.ROOT)) {
    "png", "jpg", "jpeg", "webp", "gif", "bmp" -> BrowserFileKind.IMAGE
    "pdf" -> BrowserFileKind.PDF
    "docx", "xlsx", "pptx", "doc", "xls", "ppt" -> BrowserFileKind.OFFICE
    "txt", "md", "json", "csv", "log", "xml", "html", "kt", "py", "js", "yaml", "yml", "ini", "srt" ->
        BrowserFileKind.TEXT
    else -> BrowserFileKind.OTHER
}

internal fun validateBrowserName(directory: Path, name: String): FileNameProblem? {
    if (name.isBlank() || name.startsWith('.') || name.any { it == '/' || it == '\\' || it.isISOControl() }) {
        return FileNameProblem.INVALID
    }
    val path = try {
        directory.resolve(name)
    } catch (_: InvalidPathException) {
        return FileNameProblem.INVALID
    }
    if (path.parent != directory) return FileNameProblem.INVALID
    return if (Files.exists(path, NOFOLLOW_LINKS)) FileNameProblem.EXISTS else null
}

/** Strict decoding and a bounded read, including if the file grows after the size check. */
internal fun readEditableText(file: File): String? {
    if (file.length() > MAX_EDIT_BYTES) return null
    val bytes = ByteArray(MAX_EDIT_BYTES + 1)
    val size = file.inputStream().use { input ->
        var count = 0
        while (count < bytes.size) {
            val read = input.read(bytes, count, bytes.size - count)
            if (read < 0) break
            count += read
        }
        count
    }
    if (size > MAX_EDIT_BYTES) return null
    return try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, size)).toString()
            .takeUnless { '\u0000' in it }
    } catch (_: CharacterCodingException) {
        null
    }
}

internal class ProtectedFolderException : IOException()
internal class ManagedExportException : IOException()
internal class TextFileChangedException : IOException()
internal class TextFileTooLargeException : IOException()

/** Filesystem operations are synchronous; callers dispatch them to IO. */
internal class FileBrowserModel(root: File) {
    private val base: Path by lazy {
        if (Files.isSymbolicLink(root.toPath())) throw IOException("Invalid workspace root")
        root.canonicalFile.toPath()
    }

    // Reject aliases rather than following them, even aliases to another visible entry. Check
    // both the lexical path (dot names/traversal) and the on-disk path before operating on it.
    internal fun checkedPath(relative: String): Path {
        val path = base.resolve(relative)
        if (!path.startsWith(base) || path.normalize() != path ||
            (path != base && base.relativize(path).any { it.toString().startsWith('.') })
        ) throw IOException("Invalid workspace path")
        if (path != base || !Files.notExists(path, NOFOLLOW_LINKS)) requireDirectPath(path)
        return path
    }

    private fun requireDirectPath(path: Path) {
        if (Files.isSymbolicLink(path) || path.toRealPath() != path) throw IOException("Invalid workspace path")
    }

    fun list(relative: String): List<BrowserEntry> {
        val directory = checkedPath(relative)
        if (relative.isEmpty() && Files.notExists(directory, NOFOLLOW_LINKS)) return emptyList()
        return Files.newDirectoryStream(directory).use { children ->
            children.mapNotNull { path ->
                val name = path.fileName.toString()
                if (name.startsWith('.')) return@mapNotNull null
                val attrs = try {
                    Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                } catch (_: NoSuchFileException) {
                    return@mapNotNull null // An AI tool may have just moved the entry.
                }
                if (!attrs.isDirectory && !attrs.isRegularFile) return@mapNotNull null
                BrowserEntry(
                    name = name,
                    relativePath = if (relative.isEmpty()) name else "$relative/$name",
                    kind = if (attrs.isDirectory) BrowserFileKind.FOLDER else fileKind(path.toFile()),
                    size = attrs.size(),
                    modifiedAt = attrs.lastModifiedTime().toMillis(),
                )
            }.sortedWith(compareByDescending<BrowserEntry> { it.isFolder }.thenByDescending { it.modifiedAt }.thenBy { it.name })
        }
    }

    fun regularFile(relative: String): File {
        val path = checkedPath(relative)
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw IOException("Not a file")
        return path.toFile()
    }

    /** For UI hints only. Mutation methods independently check the actual resolved path. */
    fun affectsManaged(relative: String): Boolean = ManagedWorkspacePaths.affectsManaged(base, base.resolve(relative))

    private fun requireMutable(path: Path) {
        if (ManagedWorkspacePaths.affectsManaged(base, path)) throw ManagedExportException()
    }

    fun createFolder(relative: String, name: String): FileNameProblem? {
        val directory = checkedPath(relative)
        val invalid = validateBrowserName(directory, name)
        if (invalid == FileNameProblem.INVALID) return invalid
        requireMutable(directory.resolve(name))
        if (invalid != null) return invalid
        if (relative.isEmpty() && Files.notExists(directory, NOFOLLOW_LINKS)) {
            Files.createDirectories(directory)
        }
        return try {
            Files.createDirectory(checkedPath(relative).resolve(name))
            null
        } catch (_: FileAlreadyExistsException) {
            FileNameProblem.EXISTS
        }
    }

    fun rename(entry: BrowserEntry, name: String): FileNameProblem? {
        val source = checkedEntry(entry)
        requireMutable(source)
        val invalid = validateBrowserName(source.parent, name)
        if (invalid == FileNameProblem.INVALID) return invalid
        requireMutable(source.resolveSibling(name))
        if (invalid != null) return invalid
        if (entry.isFolder) visitForRemoval(source)
        return try {
            Files.move(checkedEntry(entry), source.resolveSibling(name))
            null
        } catch (_: FileAlreadyExistsException) {
            FileNameProblem.EXISTS
        }
    }

    fun delete(entry: BrowserEntry) {
        val path = checkedEntry(entry)
        requireMutable(path)
        if (entry.isFolder) {
            val paths = mutableListOf<Path>()
            visitForRemoval(path) { paths.add(it) }
            paths.forEach { child ->
                requireDirectPath(child.parent)
                Files.delete(child)
            }
        } else {
            Files.delete(path)
        }
    }

    fun saveText(relative: String, original: String, text: String) {
        if (text.length > MAX_EDIT_BYTES) throw TextFileTooLargeException()
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_EDIT_BYTES) throw TextFileTooLargeException()
        val target = regularFile(relative).toPath()
        requireMutable(target)
        val temporary = Files.createTempFile(target.parent, ".text-edit-", ".tmp")
        try {
            Files.write(temporary, bytes)
            if (readEditableText(regularFile(relative)) != original) throw TextFileChangedException()
            Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun checkedEntry(entry: BrowserEntry): Path {
        val path = checkedPath(entry.relativePath)
        val validType = if (entry.isFolder) Files.isDirectory(path, NOFOLLOW_LINKS)
        else Files.isRegularFile(path, NOFOLLOW_LINKS)
        if (path == base || !validType) throw IOException("Entry is no longer available")
        return path
    }

    // Preflight before moving/removing anything. A nested .tool-state must stay untouched,
    // and walking without FOLLOW_LINKS means linked folders are never traversed.
    private fun visitForRemoval(root: Path, onPath: (Path) -> Unit = {}) {
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkProtected(dir)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkProtected(file)
                onPath(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                onPath(dir)
                return FileVisitResult.CONTINUE
            }

            private fun checkProtected(path: Path) {
                if (path.fileName.toString() == ".tool-state") throw ProtectedFolderException()
            }
        })
    }
}
