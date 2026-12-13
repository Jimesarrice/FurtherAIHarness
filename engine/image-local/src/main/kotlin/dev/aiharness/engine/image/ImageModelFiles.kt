package dev.aiharness.engine.image

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.CancellationException

object ImageModelFiles {
    // Exact v0.4.0 REQUIRED_FILES, EDIT_FILES and TURBO_DIT_FILES. The app also uses
    // the corresponding vendor checks before entering JNI.
    val base = listOf(
        "img_in.mnn", "img_in.mnn.weight", "txt_in.mnn", "txt_in.mnn.weight",
        "text_encoder/llm.mnn", "text_encoder/llm.mnn.weight", "text_encoder/embeddings_int4.bin",
        "text_encoder/tokenizer.txt", "text_encoder/llm_config.json", "text_encoder/te_config.json",
        "text_encoder/te_llm_config.json", "dit.mnn", "dit.mnn.weight", "vae_decoder_tiny.mnn",
        "vae_encoder_tiny.mnn",
    )
    val edit = listOf("text_encoder/visual.mnn", "text_encoder/visual.mnn.weight",
        "text_encoder/te_vl_config.json", "text_encoder/te_vl_llm_config.json")
    val turbo = listOf("dit_turbo.mnn", "dit_turbo.mnn.weight")
    val all = (base + edit + turbo).toSet()

    fun inspect(root: File): ModelStatus {
        fun missing(paths: List<String>) = paths.filter { path ->
            val file = File(root, path)
            !file.isFile || file.length() <= 0 || file.canonicalFile != File(root.canonicalFile, path)
        }
        return ModelStatus(missing(base), missing(edit), missing(turbo), size(root))
    }

    fun size(root: File): Long = when {
        Files.isSymbolicLink(root.toPath()) -> 0L
        root.isFile -> root.length()
        else -> root.listFiles().orEmpty().sumOf(::size)
    }
}

data class ModelStatus(val missingBase: List<String>, val missingEdit: List<String>, val missingTurbo: List<String>, val bytes: Long) {
    val baseReady get() = missingBase.isEmpty()
    val editReady get() = baseReady && missingEdit.isEmpty()
    val turboReady get() = baseReady && missingTurbo.isEmpty()
}

data class ModelInput(val path: String, val bytes: Long, val open: () -> InputStream)
data class ImportProgress(val copied: Long, val total: Long)
enum class ImportError { INVALID_FILES, NO_SPACE, IO }
class ImportFailure(val code: ImportError) : java.io.IOException(code.name)

/** Serialised with inference by the host. Stage beside the live directory for same-volume renames. */
class ImageModelImporter(private val root: File, private val usable: (File) -> Long = File::getUsableSpace) {
    private val parent = requireNotNull(root.absoluteFile.parentFile)
    private val stage get() = File(parent, ".${root.name}.staging")
    private val backup get() = File(parent, ".${root.name}.backup")

    fun recover() {
        if (backup.exists()) {
            if (root.exists()) deleteTree(backup) else Files.move(backup.toPath(), root.toPath(), ATOMIC_MOVE)
        }
        deleteTree(stage)
    }

    fun delete() {
        recover()
        if (root.exists()) {
            Files.move(root.toPath(), stage.toPath(), ATOMIC_MOVE)
            deleteTree(stage)
        }
    }

    private fun deleteTree(file: File) {
        if (!Files.isSymbolicLink(file.toPath())) file.listFiles()?.forEach(::deleteTree)
        Files.deleteIfExists(file.toPath())
    }

    fun install(inputs: List<ModelInput>, progress: (ImportProgress) -> Unit, cancelled: () -> Boolean) {
        val names = inputs.map { it.path }.toSet()
        if (names.size != inputs.size || !names.containsAll(ImageModelFiles.base) ||
            names.any { it !in ImageModelFiles.all } || inputs.any { it.bytes <= 0 } ||
            listOf(ImageModelFiles.edit, ImageModelFiles.turbo).any { group -> group.any { it in names } && !names.containsAll(group) }
        ) throw ImportFailure(ImportError.INVALID_FILES)
        val total = try { inputs.fold(0L) { sum, file -> Math.addExact(sum, file.bytes) } }
            catch (_: ArithmeticException) { throw ImportFailure(ImportError.INVALID_FILES) }
        if (!parent.isDirectory && !parent.mkdirs()) throw ImportFailure(ImportError.IO)
        recover()
        val free = usable(parent)
        if (free < total || free - total < 16L * 1024 * 1024) throw ImportFailure(ImportError.NO_SPACE)
        fun checkpoint() { if (cancelled()) throw CancellationException() }
        checkpoint()
        if (!stage.mkdir()) throw ImportFailure(ImportError.IO)
        var copied = 0L
        var lastReport = 0L
        val buffer = ByteArray(1024 * 1024)
        try {
            progress(ImportProgress(0, total))
            for (entry in inputs) {
                checkpoint()
                val output = File(stage, entry.path)
                output.parentFile?.mkdirs()
                val part = File(output.parentFile, output.name + ".part")
                entry.open().use { source ->
                    part.outputStream().use { target ->
                        var count = 0L
                        while (true) {
                            checkpoint()
                            val n = source.read(buffer)
                            if (n < 0) break
                            if (entry.bytes - count < n) throw ImportFailure(ImportError.INVALID_FILES)
                            target.write(buffer, 0, n)
                            count += n
                            copied += n
                            if (copied - lastReport >= 8 * 1024 * 1024) {
                                progress(ImportProgress(copied, total)); lastReport = copied
                            }
                        }
                        if (count != entry.bytes) throw ImportFailure(ImportError.INVALID_FILES)
                        target.fd.sync()
                    }
                }
                Files.move(part.toPath(), output.toPath(), ATOMIC_MOVE)
            }
            progress(ImportProgress(copied, total))
            checkpoint()
            if (root.exists()) Files.move(root.toPath(), backup.toPath(), ATOMIC_MOVE)
            try {
                Files.move(stage.toPath(), root.toPath(), ATOMIC_MOVE)
            } catch (error: Exception) {
                if (backup.exists()) Files.move(backup.toPath(), root.toPath(), ATOMIC_MOVE)
                throw error
            }
            // A committed install is successful even if cleanup has to be retried on recovery.
            runCatching { deleteTree(backup) }
        } finally {
            deleteTree(stage)
        }
    }
}
