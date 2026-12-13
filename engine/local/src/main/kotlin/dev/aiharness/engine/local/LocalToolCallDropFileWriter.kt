package dev.aiharness.engine.local

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

/** Blocking writer for a dedicated app-private directory. Call off the token-streaming thread. */
class LocalToolCallDropFileWriter(
    private val directory: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    @Synchronized
    fun write(sample: DroppedCallSample, modelFileName: String) {
        val dir = Files.createDirectories(directory.toPath())
        val existing = listDrops(dir)
        val newest = existing.lastOrNull()
        val millis = maxOf(nowMillis(), newest?.millis ?: 0)
        var sequence = if (newest?.millis == millis) newest.sequence + 1 else 0L
        val header = buildString {
            appendLine("modelFileName=${modelFileName.replace('\r', ' ').replace('\n', ' ')}")
            appendLine("reason=${sample.reason}")
            appendLine("format=${sample.format}")
            appendLine("explicitCloseSeen=${sample.explicitCloseSeen}")
            appendLine("finishReason=${sample.finishReason ?: "unknown"}")
            appendLine("totalCharLength=${sample.totalCharLength}")
            appendLine("truncated=${sample.truncated}")
            appendLine("--- RAW TEXT ---")
        }
        while (true) {
            val path = dir.resolve("drop-$millis-${sequence++}.txt")
            val output = try {
                Files.newOutputStream(path, CREATE_NEW, WRITE)
            } catch (_: FileAlreadyExistsException) {
                continue
            }
            try {
                output.bufferedWriter(Charsets.UTF_8).use {
                    it.write(header)
                    it.write(sample.rawText)
                }
            } catch (failure: Exception) {
                runCatching { Files.deleteIfExists(path) }
                throw failure
            }
            break
        }
        rotate(dir)
    }

    private fun rotate(dir: Path) {
        val files = listDrops(dir)
        var remaining = files.size
        var bytes = files.sumOf { it.bytes }
        for (file in files) {
            if (remaining <= MAX_FILES && bytes <= MAX_BYTES) break
            Files.delete(file.path)
            remaining--
            bytes -= file.bytes
        }
    }

    private fun listDrops(dir: Path): List<DropFile> = Files.newDirectoryStream(dir, "drop-*.txt").use { paths ->
        paths.mapNotNull { path ->
            val match = FILE_NAME.matchEntire(path.fileName.toString()) ?: return@mapNotNull null
            val millis = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val sequence = match.groupValues[2].toLongOrNull() ?: return@mapNotNull null
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return@mapNotNull null
            DropFile(path, millis, sequence, Files.size(path))
        }.sortedWith(compareBy(DropFile::millis, DropFile::sequence))
    }

    private data class DropFile(val path: Path, val millis: Long, val sequence: Long, val bytes: Long)

    private companion object {
        val FILE_NAME = Regex("drop-([0-9]+)-([0-9]+)[.]txt")
        const val MAX_FILES = 10
        const val MAX_BYTES = 1024L * 1024
    }
}
