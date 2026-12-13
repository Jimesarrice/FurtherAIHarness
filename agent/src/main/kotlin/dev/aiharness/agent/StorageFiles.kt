package dev.aiharness.agent

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** Logical bytes only. Bounded traversal, with no reads of file contents or traversal of symlinks. */
object StorageFiles {
    data class Size(val bytes: Long = 0, val files: Int = 0, val errors: Int = 0, val limited: Boolean = false) {
        operator fun plus(other: Size) = Size(bytes + other.bytes, files + other.files,
            errors + other.errors, limited || other.limited)
    }

    fun measure(root: File, excludeChildren: Set<String> = emptySet(), limit: Int = 100_000,
        includeChild: (File) -> Boolean = { true }): Size {
        require(limit > 0)
        val rootPath = root.toPath().toAbsolutePath().normalize()
        var bytes = 0L
        var files = 0
        var errors = 0
        var remaining = limit
        var limited = false
        fun visit(path: Path, depth: Int) {
            if (remaining == 0 || depth > 100) { limited = true; return }
            remaining--
            try {
                val attrs = attributes(path)
                if (attrs.isRegularFile) { bytes += attrs.size(); files++ }
                if (attrs.isDirectory) Files.newDirectoryStream(path).use { children ->
                    for (child in children) {
                        if (remaining == 0) { limited = true; break }
                        if (depth == 0 && (child.fileName.toString() in excludeChildren || !includeChild(child.toFile()))) {
                            remaining--
                            continue
                        }
                        visit(child, depth + 1)
                    }
                }
            } catch (_: NoSuchFileException) {
                if (depth != 0) errors++
            } catch (_: IOException) { errors++ }
            catch (_: java.nio.file.DirectoryIteratorException) { errors++ }
            catch (_: SecurityException) { errors++ }
        }
        visit(rootPath, 0)
        return Size(bytes, files, errors, limited)
    }

    internal fun attributes(path: Path): BasicFileAttributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
}

