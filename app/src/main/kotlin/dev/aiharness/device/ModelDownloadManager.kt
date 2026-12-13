package dev.aiharness.device

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import javax.inject.Singleton

enum class DownloadStatus { IDLE, PREPARING, DOWNLOADING, VERIFYING, COMPLETED, FAILED, CANCELLED }

data class DownloadState(
    val modelId: String = "",
    val fileName: String = "",
    val status: DownloadStatus = DownloadStatus.IDLE,
    val mirror: DownloadMirror? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val bytesPerSec: Long = 0L,
    val message: String? = null,
)

/**
 * App 内模型下载器，依次尝试魔塔、Hugging Face 镜像、Hugging Face 官方和自建托底。
 *
 * - 单独 scope：页面退出后下载继续；进程被杀时 .part 留盘，下次同模型自动续传。
 * - 先写 `<name>.part`，校验字节数和摘要后改名；网络失败保留 .part 供下一镜像/下次继续。
 * - 手动跟随 CDN 跳转，每跳保留 Range/UA；CDN 忽略 Range（200）时从头写。
 */
@Singleton
class ModelDownloadManager @Inject constructor(
    private val store: LocalModelStore,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    private var job: Job? = null
    private var requestedFileName: String? = null

    fun start(model: DownloadableModel) = start(model) { it.openConnection() as HttpURLConnection }

    @Synchronized
    internal fun start(model: DownloadableModel, connect: (URL) -> HttpURLConnection) {
        val running = job
        if (running?.isActive == true && requestedFileName == model.fileName) return
        running?.cancel()
        requestedFileName = model.fileName
        _state.value = DownloadState(model.id, model.fileName, DownloadStatus.PREPARING)
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            // A cancelled blocking read may still own the .part file until it returns.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { running?.join() }
            try {
                coroutineContext.ensureActive()
                _state.value = DownloadState(model.id, model.fileName, DownloadStatus.PREPARING)
                val manifest = DownloadManifests.requireLoaded()
                val projector = manifest.visionProjectors.any { it.download == model }
                val directory = store.downloadDirectory(projector)
                val finalFile = File(directory, model.fileName)
                val alreadyInstalled = if (projector) store.hasVerifiedVisionProjector(model)
                    else finalFile.isFile && (model.sizeBytes <= 0 || finalFile.length() == model.sizeBytes)
                if (alreadyInstalled) {
                    if (projector || manifest.visionProjectors.any { model.id in it.modelIds }) {
                        store.refresh()
                    }
                    _state.value = completed(model, finalFile.length(), null)
                    return@launch
                }
                val part = File(directory, StorageBudget.partialName(model.fileName))
                if (model.sizeBytes > 0 && part.length() > model.sizeBytes) part.delete()

                if (model.sizeBytes > 0) {
                    val need = (model.sizeBytes - part.length()).coerceAtLeast(0)
                    val check = StorageBudget.check(directory.usableSpace, need)
                    if (!check.ok) {
                        _state.value = DownloadState(
                            modelId = model.id,
                            fileName = model.fileName,
                            status = DownloadStatus.FAILED,
                            downloadedBytes = part.length(),
                            totalBytes = model.sizeBytes,
                            message = "存储空间不足：还需 ${formatBytes(check.missingBytes)}，可用 ${formatBytes(check.availableBytes)}",
                        )
                        return@launch
                    }
                }

                val errors = mutableListOf<String>()
                val trusted = projector || model in manifest.chatModels
                val attempts = orderedModelSources(model.sources).flatMap { source ->
                    DownloadTransport.attempts(source, trusted).map { source to it }
                }
                for ((source, attempt) in attempts) {
                    try {
                        coroutineContext.ensureActive()
                        _state.value = DownloadState(
                            modelId = model.id,
                            fileName = model.fileName,
                            status = DownloadStatus.DOWNLOADING,
                            mirror = source.mirror,
                            downloadedBytes = part.length(),
                            totalBytes = model.sizeBytes,
                            message = errors.lastOrNull()?.let { "切换镜像：$it" },
                        )
                        downloadFrom(source, attempt, model, part, connect)
                        if (model.sizeBytes > 0 && part.length() != model.sizeBytes) {
                            throw IOException("大小不符：${part.length()} / ${model.sizeBytes}")
                        }
                        _state.value = DownloadState(
                            modelId = model.id,
                            fileName = model.fileName,
                            status = DownloadStatus.VERIFYING,
                            mirror = source.mirror,
                            downloadedBytes = part.length(),
                            totalBytes = model.sizeBytes,
                        )
                        if (model.sha256.isNotBlank()) {
                            val actual = FileDigest.sha256(part)
                            if (!actual.equals(model.sha256, ignoreCase = true)) {
                                Log.w(TAG, "SHA256 mismatch for ${model.fileName}: $actual")
                                part.delete()
                                throw IOException("SHA256 不符：${actual.take(12)}…")
                            }
                        }
                        coroutineContext.ensureActive()
                        if (projector) {
                            store.installVisionProjector(part, model)
                        } else {
                            if (finalFile.exists()) finalFile.delete()
                            if (!part.renameTo(finalFile)) {
                                part.copyTo(finalFile, overwrite = true)
                                part.delete()
                            }
                            store.refresh()
                        }
                        _state.value = completed(model, finalFile.length(), source.mirror)
                        return@launch
                    } catch (ce: CancellationException) {
                        _state.value = DownloadState(
                            modelId = model.id,
                            fileName = model.fileName,
                            status = DownloadStatus.CANCELLED,
                            mirror = source.mirror,
                            downloadedBytes = part.length(),
                            totalBytes = model.sizeBytes,
                            message = "已取消，下次继续",
                        )
                        throw ce
                    } catch (t: Throwable) {
                        coroutineContext.ensureActive()
                        val msg = "${source.mirror.name}: ${t.message ?: t.javaClass.simpleName}"
                        errors += msg
                        Log.w(TAG, "download source failed: $msg")
                        _state.value = DownloadState(
                            modelId = model.id,
                            fileName = model.fileName,
                            status = DownloadStatus.DOWNLOADING,
                            mirror = source.mirror,
                            downloadedBytes = part.length(),
                            totalBytes = model.sizeBytes,
                            message = errors.joinToString("；"),
                        )
                    }
                }
                _state.value = DownloadState(
                    modelId = model.id,
                    fileName = model.fileName,
                    status = DownloadStatus.FAILED,
                    downloadedBytes = part.length(),
                    totalBytes = model.sizeBytes,
                    message = errors.joinToString("；").ifEmpty { "所有镜像均失败" },
                )
            } catch (ce: CancellationException) {
                _state.value = DownloadState(model.id, model.fileName, DownloadStatus.CANCELLED)
                throw ce
            } catch (t: Throwable) {
                _state.value = DownloadState(
                    modelId = model.id,
                    fileName = model.fileName,
                    status = DownloadStatus.FAILED,
                    message = t.message ?: t.javaClass.simpleName,
                )
            }
        }
        job?.start()
    }

    @Synchronized
    fun cancel() {
        job?.cancel()
    }

    /** 删除某个模型的 `.part`；该模型正在下载时拒绝（先取消再清理）。 */
    @Synchronized
    fun clearPartial(fileName: String): Boolean {
        val current = _state.value
        if (job?.isCompleted == false && (current.fileName == fileName || requestedFileName == fileName)) return false
        val projector = DownloadCatalog.visionProjectors.any { it.download.fileName == fileName }
        val part = File(store.downloadDirectory(projector), StorageBudget.partialName(fileName))
        val deleted = !part.exists() || part.delete()
        if (deleted && current.fileName == fileName) _state.value = DownloadState()
        return deleted
    }

    @Synchronized
    internal fun downloading(): Boolean = job?.isCompleted == false

    private fun completed(model: DownloadableModel, bytes: Long, mirror: DownloadMirror?) =
        DownloadState(
            modelId = model.id,
            fileName = model.fileName,
            status = DownloadStatus.COMPLETED,
            mirror = mirror,
            downloadedBytes = bytes,
            totalBytes = bytes,
        )

    private suspend fun downloadFrom(
        source: MirrorSource,
        attempt: DownloadTransport.Attempt,
        model: DownloadableModel,
        part: File,
        connect: (URL) -> HttpURLConnection,
    ) {
        val expected = model.sizeBytes
        var existing = part.length()
        if (expected > 0 && existing == expected) return
        if (expected > 0 && existing > expected) {
            part.delete()
            existing = 0
        }
        val need = if (expected > 0) (expected - existing).coerceAtLeast(0) else 0
        if (need > 0) {
            val check = StorageBudget.check(requireNotNull(part.parentFile).usableSpace, need)
            if (!check.ok) {
                throw IOException("存储空间不足：还需 ${formatBytes(check.missingBytes)}")
            }
        }

        val conn = DownloadTransport.open(attempt.url, attempt.pinnedHttpFallback, connect) {
            it.connectTimeout = 20_000
            it.readTimeout = 60_000
            it.setRequestProperty("User-Agent", "AiHarness/0.2 (Android)")
            it.setRequestProperty("Accept", "*/*")
            it.setRequestProperty("Accept-Encoding", "identity")
            if (existing > 0) it.setRequestProperty("Range", "bytes=$existing-")
        }
        try {
            val code = conn.responseCode
            when {
                code == HttpURLConnection.HTTP_NOT_FOUND -> throw IOException("HTTP 404")
                code == 416 -> {
                    if (expected > 0 && existing == expected) return
                    throw IOException("HTTP 416")
                }
                code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL ->
                    throw IOException("HTTP $code")
            }
            val append = code == HttpURLConnection.HTTP_PARTIAL && existing > 0
            if (!append) part.delete()
            val serverLength = conn.contentLengthLong
            val total = when {
                expected > 0 -> expected
                append -> existing + serverLength.coerceAtLeast(0)
                serverLength > 0 -> serverLength
                else -> 0
            }
            var downloaded = if (append) existing else 0L
            var lastUpdate = System.currentTimeMillis()
            var lastBytes = downloaded
            _state.value = DownloadState(
                modelId = model.id,
                fileName = model.fileName,
                status = DownloadStatus.DOWNLOADING,
                mirror = source.mirror,
                downloadedBytes = downloaded,
                totalBytes = total,
            )

            FileOutputStream(part, append).use { out ->
                conn.inputStream.use { input ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate >= 400) {
                            val speed = (downloaded - lastBytes) * 1000 /
                                (now - lastUpdate).coerceAtLeast(1)
                            _state.value = DownloadState(
                                modelId = model.id,
                                fileName = model.fileName,
                                status = DownloadStatus.DOWNLOADING,
                                mirror = source.mirror,
                                downloadedBytes = downloaded,
                                totalBytes = total,
                                bytesPerSec = speed,
                            )
                            lastUpdate = now
                            lastBytes = downloaded
                        }
                    }
                }
            }
            if (expected > 0 && downloaded != expected) {
                throw IOException("大小不符：$downloaded / $expected")
            }
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        const val TAG = "AIH-DOWNLOAD"
        const val BUFFER_BYTES = 256 * 1024
    }
}
