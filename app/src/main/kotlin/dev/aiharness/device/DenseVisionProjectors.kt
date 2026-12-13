package dev.aiharness.device

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/** Used by the store on IO workers while holding its mutation lock. */
internal class DenseVisionProjectors {
    private data class Stamp(val bytes: Long, val modified: FileTime, val key: Any?)
    private data class Verified(val stamp: Stamp, val digest: String)

    private val digests = mutableMapOf<File, Verified>()

    fun forget(file: File) { digests.remove(file) }

    fun matches(file: File, entries: List<DownloadableModel>): DownloadableModel? {
        val stamp = stamp(file) ?: return null
        val candidates = entries.filter { it.sizeBytes == stamp.bytes }
        if (candidates.isEmpty()) return null
        val digest = digests[file]?.takeIf { it.stamp == stamp }?.digest ?: run {
            val hash = runCatching { FileDigest.sha256(file) }.getOrNull() ?: return null
            if (stamp(file) != stamp) return null
            digests[file] = Verified(stamp, hash)
            hash
        }
        return candidates.firstOrNull { it.sha256 == digest }
    }

    fun rememberMove(from: File, to: File, digest: String) {
        forget(from)
        forget(to)
        stamp(to)?.let { digests[to] = Verified(it, digest) }
    }

    data class Snapshot(
        val byModel: Map<String, File> = emptyMap(),
        val installed: Map<String, File> = emptyMap(),
    )

    fun snapshot(
        models: List<LocalModelInfo>,
        projectorDir: File,
        projectors: List<DownloadableVisionProjector>,
        chatModels: List<DownloadableModel>,
    ): Snapshot {
        val files = models.mapTo(mutableSetOf()) { it.file }
        projectors.mapTo(files) { File(projectorDir, it.download.fileName) }
        digests.keys.retainAll(files)
        val installed = projectors.mapNotNull { projector ->
            val entry = projector.download
            val file = File(projectorDir, entry.fileName)
            if (matches(file, listOf(entry)) == null) null else projector to file
        }.toMap()
        val projectorByModel = installed.flatMap { (projector, file) -> projector.modelIds.map { it to file } }.toMap()
        val eligible = chatModels.filter { it.id in projectorByModel }
        val pairs = if (eligible.isEmpty()) emptyMap() else models.filterNot { it.isQwen4 }.mapNotNull { model ->
            val match = matches(model.file, eligible) ?: return@mapNotNull null
            model.name to projectorByModel.getValue(match.id)
        }.toMap()
        return Snapshot(pairs, installed.mapKeys { (projector, _) -> projector.download.id })
    }

    private fun stamp(file: File): Stamp? = runCatching {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (attrs.isRegularFile) Stamp(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey()) else null
    }.getOrNull()
}

internal fun isVisionProjectorArchitecture(architecture: String): Boolean =
    architecture.equals("clip", ignoreCase = true) || architecture.equals("mmproj", ignoreCase = true)
