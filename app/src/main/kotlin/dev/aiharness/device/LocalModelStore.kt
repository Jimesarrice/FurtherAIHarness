package dev.aiharness.device

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import javax.inject.Inject
import javax.inject.Singleton

data class LocalModelInfo(
    val name: String,
    val file: File,
    val isQwen4: Boolean = false,
    val ready: Boolean = true,
    private val bundleBytes: Long? = null,
    val visionProjector: File? = null,
) {
    val sizeBytes: Long get() = bundleBytes ?: file.length()
}

data class PartialDownload(
    val name: String,
    val file: File,
) {
    val sizeBytes: Long get() = file.length()
}

/**
 * 端侧 GGUF 模型仓：SAF 导入后复制到 filesDir/models，名称为唯一落盘名。
 *
 * 为什么不直接读 SAF Uri：llama.cpp 要真实文件路径与 mmap；Uri 没有稳定路径。
 * 复制后模型归 App 私有目录，卸载即清理，也不需要长期 Uri 授权。
 */
@Singleton
class LocalModelStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /** 模型落盘目录（下载器与导入共用）。 */
    val modelsDir: File get() = File(context.filesDir, MODELS_DIR).apply { mkdirs() }
    private val qwen4 = Qwen4MobiModel(context)
    private val qwen4Operations = Mutex()
    private val qwen4Downloader by lazy { Qwen4MobiDownloader(qwen4, RESERVE_BYTES) }

    private val vision = DenseVisionProjectors()
    private val _vision = MutableStateFlow(DenseVisionProjectors.Snapshot())
    internal val visionProjectors = _vision.asStateFlow()
    private val _models = MutableStateFlow(listFromDisk())

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            DownloadManifests.awaitInitialization()
            if (DownloadCatalog.visionProjectors.isNotEmpty()) refresh()
        }
    }

    /** 当前模型列表；下载/导入/删除后刷新，聊天页直接订阅。 */
    val models: StateFlow<List<LocalModelInfo>> = _models.asStateFlow()

    /** Returns a verified pairing from memory. Cold-start verification runs on an IO worker. */
    fun visionProjectorFor(fileName: String): File? = _vision.value.byModel[fileName]

    internal fun downloadDirectory(projector: Boolean): File =
        if (projector) File(modelsDir, "vision-projectors").apply { mkdirs() } else modelsDir

    fun list(): List<LocalModelInfo> = listFromDisk()

    @Synchronized
    fun refresh() {
        val models = listFromDisk()
        val snapshot = vision.snapshot(models, downloadDirectory(projector = true),
            DownloadCatalog.visionProjectors, DownloadCatalog.entries)
        _vision.value = snapshot
        _models.value = models.map { it.copy(visionProjector = snapshot.byModel[it.name]) }
    }

    fun listForManagement(): List<LocalModelInfo> = listFromDisk(includeUnavailable = true)

    private fun listFromDisk(includeUnavailable: Boolean = false): List<LocalModelInfo> {
        val ordinary = modelsDir.listFiles().orEmpty().filter {
            it.name.endsWith(".gguf", ignoreCase = true) &&
                !it.name.contains("mmproj", ignoreCase = true) &&
                runCatching { !isVisionProjectorArchitecture(Qwen4MobiModel.requireOther(it)) }.getOrDefault(false)
        }.map { LocalModelInfo(it.name, it) }
        val ready = qwen4.ready() && qwen4ImportError() == null
        val bundle = if (ready || (includeUnavailable && qwen4.hasInstallDirectory())) {
            qwen4Info(ready)
        } else null
        return (ordinary + listOfNotNull(bundle)).sortedBy { it.name.lowercase() }
    }

    fun qwen4ImportError(): String? = Qwen4MobiModel.runtimeError(context)

    fun qwen4DownloadError(sources: Qwen4DownloadSources = Qwen4DownloadSources.DEFAULT): String? {
        return try {
            sources.roots()
            qwen4ImportError() ?: run {
                qwen4Downloader.preflight()
                null
            }
        } catch (e: Exception) {
            e.message ?: "无法检查 Qwen4 下载条件。"
        }
    }

    fun qwen4DownloadSpace(): Qwen4DownloadSpace = qwen4Downloader.space()

    fun qwen4PartialDownload(): Qwen4DownloadProgress? = qwen4Downloader.partial()

    suspend fun deleteQwen4PartialDownload(): Boolean = withContext(Dispatchers.IO) {
        qwen4Operations.withLock { qwen4Downloader.deletePartial() }
    }

    /** Cancel the caller's Job to stop the request and retain staging for another call. */
    suspend fun downloadQwen4(
        sources: Qwen4DownloadSources = Qwen4DownloadSources.DEFAULT,
        onProgress: (Qwen4DownloadProgress) -> Unit = {},
    ): LocalModelInfo = withContext(Dispatchers.IO) {
        val roots = sources.roots()
        qwen4ImportError()?.let { error(it) }
        qwen4Operations.withLock {
            try {
                qwen4Downloader.download(roots, onProgress)
                qwen4Info()
            } finally {
                refresh()
            }
        }
    }

    suspend fun importQwen4(tree: Uri): LocalModelInfo {
        val signal = CancellationSignal()
        return qwen4Operations.withLock {
            withQwen4Import(::qwen4ImportError, signal::cancel) { cancellation ->
                copyQwen4(tree, signal, cancellation)
            }
        }
    }

    private fun qwen4Info(ready: Boolean = true) =
        LocalModelInfo(Qwen4MobiModel.NAME, qwen4.dense, isQwen4 = true, ready = ready, bundleBytes = qwen4.sizeBytes)

    private fun copyQwen4(
        tree: Uri,
        signal: CancellationSignal,
        cancellation: Qwen4ImportCancellation,
    ): LocalModelInfo {
        require(DocumentsContract.isTreeUri(tree)) { Qwen4MobiModel.IMPORT_REQUIRED }
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val folders = qwen4Children(tree, rootId, signal)
        val sources = qwen4.parts.groupBy { it.path.substringBefore('/') }.flatMap { (folder, parts) ->
            cancellation.checkActive()
            val folderId = folders[folder]?.takeIf { it.directory }?.id ?: error(Qwen4MobiModel.IMPORT_REQUIRED)
            val children = qwen4Children(tree, folderId, signal)
            parts.map { part ->
                val item = children[part.path.substringAfter('/')]?.takeUnless { it.directory }
                    ?: error("模型目录缺少文件：${part.path}")
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, item.id)
                part.path to Qwen4MobiModel.Source(item.bytes) {
                    val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r", signal)
                        ?: error("无法读取：${part.path}")
                    cancellation.own(descriptor) { it.createInputStream() }
                }
            }
        }.toMap()
        qwen4.install(sources, RESERVE_BYTES, cancellation::checkActive)
        refresh()
        return qwen4Info()
    }

    private data class Qwen4Document(val id: String, val bytes: Long, val directory: Boolean)

    private fun qwen4Children(tree: Uri, parent: String, signal: CancellationSignal): Map<String, Qwen4Document> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        return context.contentResolver.query(children, columns, null, null, null, signal)?.use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    val doc = Qwen4Document(cursor.getString(0), cursor.getLong(2),
                        cursor.getString(3) == DocumentsContract.Document.MIME_TYPE_DIR)
                    require(put(name, doc) == null) { "模型目录有重复文件名：$name" }
                }
            }
        } ?: error(Qwen4MobiModel.IMPORT_REQUIRED)
    }

    fun import(uri: Uri): LocalModelInfo = importGguf(uri, projectorOnly = false)

    internal fun importVisionProjector(uri: Uri) {
        importGguf(uri, projectorOnly = true)
    }

    @Synchronized
    private fun importGguf(uri: Uri, projectorOnly: Boolean): LocalModelInfo {
        val resolver = context.contentResolver
        val displayName = queryString(resolver, uri, OpenableColumns.DISPLAY_NAME)
            ?: "model-${System.currentTimeMillis()}.gguf"
        val name = sanitizeModelFileName(displayName)
        require(name.endsWith(".gguf", ignoreCase = true)) { "仅支持 .gguf 模型文件" }

        require(projectorOnly || !Qwen4MobiModel.matchesFamily(name)) { Qwen4MobiModel.IMPORT_REQUIRED }
        val expected = queryLong(resolver, uri, OpenableColumns.SIZE)
        val destination = downloadDirectory(projectorOnly)
        val entries = if (projectorOnly) DownloadCatalog.visionProjectors.map { it.download } else emptyList()
        val largestProjector = if (projectorOnly) {
            requireNotNull(entries.maxOfOrNull { it.sizeBytes }) { context.getString(R.string.vision_projector_invalid) }
        } else null
        if (projectorOnly && expected > 0) {
            require(entries.any { it.sizeBytes == expected }) { context.getString(R.string.vision_projector_invalid) }
        }
        if (expected > 0 && destination.usableSpace < expected + RESERVE_BYTES) {
            error("存储空间不足：需要 ${formatBytes(expected)}，可用 ${formatBytes(destination.usableSpace)}")
        }

        val stage = Files.createTempFile(destination.toPath(), ".single-import-", ".tmp").toFile()
        val target: File
        try {
            resolver.openInputStream(uri)?.use { input ->
                stage.outputStream().use { output ->
                    if (largestProjector == null) {
                        input.copyTo(output)
                    } else {
                        val limit = expected.takeIf { it > 0 } ?: largestProjector
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var copied = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            copied += count
                            require(copied <= limit) {
                                context.getString(R.string.vision_projector_invalid)
                            }
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } ?: error("无法读取所选文件")
            if (expected > 0 && stage.length() != expected) {
                error("导入不完整：${stage.length()} / $expected 字节")
            }
            val architecture = Qwen4MobiModel.requireOther(stage)
            if (projectorOnly) {
                require(isVisionProjectorArchitecture(architecture)) { context.getString(R.string.vision_projector_invalid) }
                val entry = vision.matches(stage, entries)
                    ?: error(context.getString(R.string.vision_projector_invalid))
                target = File(destination, entry.fileName)
                if (vision.matches(target, listOf(entry)) == null) {
                    Files.move(stage.toPath(), target.toPath(), ATOMIC_MOVE)
                    vision.rememberMove(stage, target, entry.sha256)
                }
            } else {
                require(!isVisionProjectorArchitecture(architecture) && !name.contains("mmproj", ignoreCase = true)) {
                    context.getString(R.string.vision_projector_use_import)
                }
                target = uniqueTarget(name)
                check(!target.exists()) { "已有同名模型，未覆盖。" }
                Files.move(stage.toPath(), target.toPath(), ATOMIC_MOVE)
            }
        } finally {
            vision.forget(stage)
            stage.delete()
        }
        refresh()
        return LocalModelInfo(target.name, target)
    }

    @Synchronized
    internal fun installVisionProjector(part: File, entry: DownloadableModel) {
        val target = File(downloadDirectory(projector = true), entry.fileName)
        if (vision.matches(target, listOf(entry)) == null) {
            Files.move(part.toPath(), target.toPath(), ATOMIC_MOVE)
            vision.rememberMove(part, target, entry.sha256)
        } else {
            part.delete()
        }
        refresh()
    }

    @Synchronized
    internal fun hasVerifiedVisionProjector(entry: DownloadableModel): Boolean =
        vision.matches(File(downloadDirectory(projector = true), entry.fileName), listOf(entry)) != null

    @Synchronized
    internal fun deleteVisionProjector(id: String): Boolean {
        val entry = DownloadCatalog.visionProjectorById(id)?.download ?: return false
        val target = File(downloadDirectory(projector = true), entry.fileName)
        if (target.exists() && !target.delete()) return false
        vision.forget(target)
        refresh()
        return true
    }

    @Synchronized
    fun delete(model: LocalModelInfo): Boolean {
        if (model.isQwen4) {
            if (!qwen4Operations.tryLock()) return false
            return try {
                qwen4.delete(model.file)
            } finally {
                try {
                    refresh()
                } finally {
                    qwen4Operations.unlock()
                }
            }
        }
        val parent = model.file.parentFile?.canonicalFile ?: return false
        if (parent != modelsDir.canonicalFile) return false
        val deleted = model.file.delete()
        if (deleted) refresh()
        return deleted
    }

    fun partials(): List<PartialDownload> =
        (modelsDir.listFiles().orEmpty().asList() + downloadDirectory(projector = true).listFiles().orEmpty().asList())
            .filter { it.isFile && it.name.endsWith(".part", ignoreCase = true) }
            .sortedBy { it.name.lowercase() }
            .map { PartialDownload(it.name, it) }

    fun deletePartial(part: PartialDownload): Boolean {
        val parent = part.file.parentFile?.canonicalFile ?: return false
        if (parent != modelsDir.canonicalFile) return false
        if (!part.name.endsWith(".part", ignoreCase = true)) return false
        return part.file.delete()
    }

    fun byName(name: String): LocalModelInfo? = list().firstOrNull { it.name == name }

    private fun uniqueTarget(name: String): File {
        var candidate = File(modelsDir, name)
        if (!candidate.exists()) return candidate
        val base = name.removeSuffix(".gguf")
        var i = 1
        while (true) {
            candidate = File(modelsDir, "$base-$i.gguf")
            if (!candidate.exists()) return candidate
            i++
        }
    }

    private fun queryString(resolver: ContentResolver, uri: Uri, column: String): String? =
        runCatching {
            resolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(column)) else null
            }
        }.getOrNull()

    private fun queryLong(resolver: ContentResolver, uri: Uri, column: String): Long =
        runCatching {
            resolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getLong(c.getColumnIndexOrThrow(column)) else 0L
            }
        }.getOrNull() ?: 0L

    companion object {
        private const val MODELS_DIR = "models"
        private const val RESERVE_BYTES = 512L * 1024 * 1024
    }
}

/**
 * 文件名清洗（纯函数，JVM 可测）：去路径、替换非法字符、强制 .gguf、限长。
 * 不允许 `..`，避免任何落盘路径逃逸。
 */
internal fun sanitizeModelFileName(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
    val cleaned = base.map { ch ->
        if (ch.isLetterOrDigit() || ch in "._- ()[]{}") ch else '_'
    }.joinToString("").trim().trim('.')
    val withExt = when {
        cleaned.isBlank() -> "model.gguf"
        cleaned.endsWith(".gguf", ignoreCase = true) -> cleaned
        else -> "$cleaned.gguf"
    }
    if (withExt.length <= 120) return withExt
    val stem = withExt.removeSuffix(".gguf").take(115).trimEnd('.', ' ')
    return "$stem.gguf"
}

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.2f GB", bytes / 1073741824.0)
    bytes >= 1024L * 1024 -> String.format(java.util.Locale.ROOT, "%.0f MB", bytes / 1048576.0)
    else -> String.format(java.util.Locale.ROOT, "%.0f KB", bytes / 1024.0)
}
