package dev.aiharness.agent

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException

/** A single definition for totals and the paged breakdown of app-owned storage. */
class StorageInventory(
    files: File,
    cache: File,
    codeCache: File,
    noBackup: File,
    externalFiles: File?,
    externalCache: File?,
) {
    @ConsistentCopyVisibility
    data class Category internal constructor(val id: String, val root: File?, val size: StorageFiles.Size)
    data class Usage(val size: StorageFiles.Size, val available: Boolean, val incomplete: Boolean)
    data class Item(val name: String, val directory: Boolean, val size: StorageFiles.Size)
    data class Details(val total: Category, val discloseEntries: Boolean, val count: Int,
        val items: List<Item>, val nextOffset: Int, val listIncomplete: Boolean)

    private class Spec(val root: File?, val include: Set<String>? = null, val exclude: Set<String> = emptySet(),
        val totalsOnly: Boolean = false, val anchor: File? = root) {
        fun includes(name: String) = (include == null || name in include) && name !in exclude
        fun usable(): Boolean {
            val base = anchor ?: return false
            val target = root ?: return false
            val basePath = base.absoluteFile.toPath().normalize()
            val targetPath = target.absoluteFile.toPath().normalize()
            if (!targetPath.startsWith(basePath)) return false
            var current = targetPath
            while (true) {
                if (Files.isSymbolicLink(current)) return false
                if (current == basePath) return true
                current = current.parent
            }
        }
    }

    private val parent = checkNotNull(files.absoluteFile.parentFile)
    private val specs = linkedMapOf(
        "models" to Spec(File(files, "models"), anchor = files),
        "speech_models" to Spec(File(files, "speech-models"), anchor = files),
        "workspace" to Spec(File(files, "agent-files"), anchor = files),
        "databases" to Spec(File(parent, "databases"), anchor = parent),
        "preferences" to Spec(File(parent, "shared_prefs"), totalsOnly = true, anchor = parent),
        "cache" to Spec(cache, anchor = parent),
        "code_cache" to Spec(codeCache, anchor = parent),
        "no_backup" to Spec(noBackup, anchor = parent),
        "other_files" to Spec(files, exclude = setOf("models", "speech-models", "agent-files")),
        "other_private" to Spec(parent, exclude = setOf("files", "databases", "shared_prefs", "cache", "code_cache", "no_backup", "lib")),
        "image_models" to Spec(externalFiles, include = IMAGE_ROOTS),
        "other_external" to Spec(externalFiles, exclude = IMAGE_ROOTS),
        "external_cache" to Spec(externalCache),
        "trash" to Spec(File(files, "agent-files/.tool-state"), include = setOf("trash", "backup"), anchor = files),
    )

    private fun total(id: String, spec: Spec): Category {
        val root = spec.root
        val size = when {
            root == null -> StorageFiles.Size()
            !spec.usable() -> StorageFiles.Size(errors = 1)
            else -> StorageFiles.measure(root) { spec.includes(it.name) }
        }
        return Category(id, root, size)
    }

    fun summary(): List<Category> = specs.filterKeys { it != "trash" }.map { (id, spec) -> total(id, spec) }

    fun details(id: String, offset: Int): Details {
        require(offset in 0..SCAN_LIMIT) { "offset须为0..$SCAN_LIMIT" }
        val spec = requireNotNull(specs[id]) { "未知category；可选summary/${specs.keys.joinToString("/")}" }
        val total = total(id, spec)
        val root = spec.root
        if (spec.totalsOnly || root == null || !spec.usable()) {
            return Details(total, !spec.totalsOnly, 0, emptyList(), 0, total.size.errors != 0)
        }
        val children = mutableListOf<File>()
        var incomplete = false
        try {
            Files.newDirectoryStream(root.toPath()).use { stream ->
                val iterator = stream.iterator()
                var remaining = SCAN_LIMIT
                while (iterator.hasNext() && remaining-- > 0) {
                    val child = iterator.next()
                    if (spec.includes(child.fileName.toString()) && !Files.isSymbolicLink(child)) children += child.toFile()
                }
                incomplete = iterator.hasNext()
            }
        } catch (_: NoSuchFileException) {
            // A normally absent app-owned directory is empty.
        } catch (_: IOException) { incomplete = true }
        catch (_: java.nio.file.DirectoryIteratorException) { incomplete = true }
        catch (_: SecurityException) { incomplete = true }
        val items = children.sortedBy { it.name }.drop(offset).take(PAGE).map {
            Item(it.name, Files.isDirectory(it.toPath(), NOFOLLOW_LINKS), StorageFiles.measure(it))
        }
        return Details(total, true, children.size, items, minOf(children.size, offset + PAGE), incomplete)
    }

    companion object {
        fun aggregate(categories: Iterable<Category?>): Usage {
            var size = StorageFiles.Size()
            var available = false
            var incomplete = false
            for (category in categories) {
                if (category?.root == null) incomplete = true
                else {
                    available = true
                    size += category.size
                    incomplete = incomplete || category.size.errors > 0 || category.size.limited
                }
            }
            return Usage(size, available, incomplete)
        }

        private const val SCAN_LIMIT = 100_000
        private const val PAGE = 100
        private val IMAGE_ROOTS = setOf("qwen_image21", ".qwen_image21.download")
    }
}
