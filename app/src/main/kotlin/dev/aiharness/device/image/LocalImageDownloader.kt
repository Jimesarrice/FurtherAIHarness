package dev.aiharness.device.image

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.device.DownloadMirror
import dev.aiharness.device.DownloadState
import dev.aiharness.device.DownloadStatus
import dev.aiharness.device.FileDigest
import dev.aiharness.device.MirrorSource
import dev.aiharness.device.StorageBudget
import dev.aiharness.device.orderedModelSources
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RemoteModelFile(val path: String, val bytes: Long, val sha256: String?)

/** Downloadable groups; [BASE] is required, [EDIT] and [TURBO] are optional extras. */
enum class LocalImagePack { BASE, EDIT, TURBO }

/**
 * Downloads Qwen-Image-2.1 MNN weights from hf-mirror.com, then Hugging Face, then the
 * configured fallback if available. This repository has no ModelScope source.
 * Files resume from `.part`, LFS files are checked against their SHA-256, and a finished set
 * moves into the model folder through [LocalImageRuntime.commitDownloaded].
 */
@Singleton
class LocalImageDownloader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val runtime: LocalImageRuntime,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state.asStateFlow()
    @Volatile private var job: Job? = null
    private val _activePacks = MutableStateFlow<Set<LocalImagePack>>(emptySet())
    val activePacks = _activePacks.asStateFlow()

    val running: Boolean get() = job?.isCompleted == false

    @Synchronized
    fun start(packs: Set<LocalImagePack>) {
        if (running || packs.isEmpty()) return
        _activePacks.value = packs
        _state.value = DownloadState(status = DownloadStatus.PREPARING)
        val staging = runtime.downloadStaging ?: run {
            _state.value = DownloadState(status = DownloadStatus.FAILED, message = "无法访问应用存储")
            return
        }
        val pending = scope.launch {
            try {
                run(staging, packs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(status = DownloadStatus.FAILED, bytesPerSec = 0,
                    message = e.message ?: e.javaClass.simpleName)
            }
        }
        job = pending
        pending.invokeOnCompletion { cause ->
            // A job cancelled before its coroutine body starts must still leave PREPARING.
            synchronized(this) {
                if (job === pending && cause is CancellationException && _state.value.status != DownloadStatus.COMPLETED) {
                    _state.value = _state.value.copy(status = DownloadStatus.CANCELLED, bytesPerSec = 0)
                }
            }
        }
        try {
            ContextCompat.startForegroundService(context, Intent(context, LocalImageDownloadService::class.java))
        } catch (_: RuntimeException) {
            // The download still runs while the app is open; it resumes later if the process dies.
        }
    }

    fun cancel() { job?.cancel() }

    /** Bytes still to fetch for [packs], given what is already installed. */
    suspend fun missingBytes(packs: Set<LocalImagePack>): Long = withContext(Dispatchers.IO) {
        pending(packs).sumOf { it.bytes }
    }

    private suspend fun pending(packs: Set<LocalImagePack>): List<RemoteModelFile> {
        val status = runtime.modelStatus()
        val missing = status?.let { it.missingBase + it.missingEdit + it.missingTurbo }?.toSet()
        return packs.flatMap(::files).filter { missing == null || it.path in missing }
    }

    private suspend fun run(staging: File, packs: Set<LocalImagePack>) {
        val files = pending(packs)
        val total = files.sumOf { it.bytes }
        if (files.isEmpty()) {
            _state.value = DownloadState(status = DownloadStatus.COMPLETED)
            return
        }
        staging.mkdirs()
        val already = files.sumOf { partFile(staging, it).length().coerceAtMost(it.bytes) }
        val budget = StorageBudget.check(staging.usableSpace, total - already)
        if (!budget.ok) throw IOException("存储空间不足：还需 ${budget.missingBytes / MB} MB")
        var doneBefore = 0L
        _state.value = DownloadState(status = DownloadStatus.PREPARING, totalBytes = total)
        for (file in files) {
            currentCoroutineContext().ensureActive()
            val finished = File(staging, file.path)
            if (!finished.isFile || finished.length() != file.bytes) {
                fetch(staging, file, doneBefore, total)
            }
            doneBefore += file.bytes
        }
        _state.value = _state.value.copy(status = DownloadStatus.VERIFYING, bytesPerSec = 0)
        withContext(NonCancellable) { runtime.commitDownloaded(staging, files.map { it.path }) }
        _state.value = DownloadState(status = DownloadStatus.COMPLETED, downloadedBytes = total, totalBytes = total)
    }

    private suspend fun fetch(staging: File, file: RemoteModelFile, doneBefore: Long, total: Long) {
        val part = partFile(staging, file)
        part.parentFile?.mkdirs()
        if (part.length() > file.bytes) part.delete()
        val errors = mutableListOf<String>()
        for ((mirror, base) in SOURCES) {
            try {
                download(base + file.path, part, file, mirror, doneBefore, total)
                if (part.length() != file.bytes) throw IOException("大小不符")
                if (file.sha256 != null) {
                    _state.value = _state.value.copy(status = DownloadStatus.VERIFYING, fileName = file.path,
                        downloadedBytes = doneBefore + file.bytes, bytesPerSec = 0)
                    if (!FileDigest.sha256(part).equals(file.sha256, ignoreCase = true)) {
                        part.delete()
                        throw IOException("校验失败")
                    }
                }
                val target = File(staging, file.path)
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) throw IOException("无法保存 ${file.path}")
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors += "${mirror.name}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        throw IOException("${file.path} 下载失败（${errors.joinToString("；")}）")
    }

    private suspend fun download(url: String, part: File, file: RemoteModelFile, mirror: DownloadMirror, doneBefore: Long, total: Long) {
        var existing = part.length()
        if (existing == file.bytes) return
        val connection = open(url, existing)
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) throw IOException("HTTP $code")
            val append = code == HttpURLConnection.HTTP_PARTIAL && existing > 0
            if (!append) existing = 0
            var written = existing
            var lastTime = System.currentTimeMillis()
            var lastBytes = written
            FileOutputStream(part, append).use { out ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (written + n > file.bytes) throw IOException("大小不符")
                        out.write(buffer, 0, n)
                        written += n
                        val now = System.currentTimeMillis()
                        if (now - lastTime >= 500) {
                            _state.value = DownloadState(modelId = "qwen-image-2.1", fileName = file.path,
                                status = DownloadStatus.DOWNLOADING, mirror = mirror,
                                downloadedBytes = doneBefore + written, totalBytes = total,
                                bytesPerSec = (written - lastBytes) * 1000 / (now - lastTime))
                            lastTime = now
                            lastBytes = written
                        }
                    }
                }
            }
        } finally { connection.disconnect() }
    }

    /** Follows redirects by hand so the Range header survives the hop to the CDN. */
    private fun open(start: String, offset: Long): HttpURLConnection {
        var url = URL(start)
        repeat(8) {
            val connection = url.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            connection.setRequestProperty("User-Agent", "AiHarness/2.1 (Android)")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location") ?: throw IOException("HTTP $code")
                connection.disconnect()
                url = URL(url, location)
                if (url.protocol != "https") throw IOException("拒绝非 HTTPS 跳转")
            } else return connection
        }
        throw IOException("跳转次数过多")
    }

    private fun partFile(staging: File, file: RemoteModelFile) = File(staging, file.path + ".part")

    companion object {
        private const val MB = 1024L * 1024
        private val SOURCES by lazy { sources(dev.aiharness.BuildConfig.QWEN_IMAGE_MIRROR) }

        internal fun sources(configuredMirror: String): List<MirrorSource> = orderedModelSources(buildList {
            add(MirrorSource(DownloadMirror.HUGGINGFACE, "https://huggingface.co/evankuo/Qwen-Image-2.1-MNN/resolve/main/"))
            val base = configuredMirror.trim()
            if (base.isNotEmpty()) {
                val uri = java.net.URI(base)
                require(uri.scheme.equals("https", ignoreCase = true) && uri.host != null &&
                    uri.rawQuery == null && uri.rawFragment == null && uri.rawUserInfo == null)
                add(MirrorSource(DownloadMirror.SELF_HOSTED, uri.toASCIIString().trimEnd('/') + "/"))
            }
        })

        fun files(pack: LocalImagePack): List<RemoteModelFile> = when (pack) {
            LocalImagePack.BASE -> base
            LocalImagePack.EDIT -> edit
            LocalImagePack.TURBO -> turbo
        }

        fun bytes(pack: LocalImagePack): Long = files(pack).sumOf { it.bytes }

        private val base = listOf(
            RemoteModelFile("img_in.mnn", 1144L, null),
            RemoteModelFile("img_in.mnn.weight", 524288L, "84ceb8c9ab500f646909606af4ff2a0e8d8deb2f14455f49b2f84e2e50201492"),
            RemoteModelFile("txt_in.mnn", 3944L, null),
            RemoteModelFile("txt_in.mnn.weight", 35684876L, "9a531bbca04c40f5d6628d033d932faaa7016fa1203f0c3b8f8052cd5b76c2f2"),
            RemoteModelFile("text_encoder/llm.mnn", 591728L, "61f0fe3b5d0447518ae5b26ab19c0b8a7f07c51f598be5f52fa0aee7405972e3"),
            RemoteModelFile("text_encoder/llm.mnn.weight", 4732532162L, "a52971cb29c0bef35ab336b370db00d676223e6d721b99e3bf0b9c70f2d9bcfe"),
            RemoteModelFile("text_encoder/embeddings_int4.bin", 388956160L, "311cd44e48dcec950bcc5cffb465ae0e2fec8154247f2ff545b7fd1240960bf4"),
            RemoteModelFile("text_encoder/tokenizer.txt", 3193555L, null),
            RemoteModelFile("text_encoder/llm_config.json", 6436L, null),
            RemoteModelFile("text_encoder/te_config.json", 253L, null),
            RemoteModelFile("text_encoder/te_llm_config.json", 6426L, null),
            RemoteModelFile("dit.mnn", 700184L, "069f8d9fe3621a26821902eed7a07d98af5387df298f2ffc664817cc0d2ad90f"),
            RemoteModelFile("dit.mnn.weight", 4472625758L, "0662e992a31c59b4ecd0a044e612877c058e5390d64c9d71b19313278f7f746a"),
            RemoteModelFile("vae_decoder_tiny.mnn", 15314004L, "11d67abd4d84fe0634f9a1bf574411b7575122b68e8d990238efb550b0a85871"),
            RemoteModelFile("vae_encoder_tiny.mnn", 15314132L, "0ee3f315ba1f047e6828785d789835edb4a3884d28a51477d97ff535232859d4"),
        )
        private val edit = listOf(
            RemoteModelFile("text_encoder/visual.mnn", 562048L, "8f1653348a94c29e56d47529dd461215c80d5380263136adee7945809f407bf7"),
            RemoteModelFile("text_encoder/visual.mnn.weight", 326728744L, "6d8b1a4886cca9ab8b8c86979f4e5291e126ac930124e9a2361833e7b11301e6"),
            RemoteModelFile("text_encoder/te_vl_config.json", 400L, null),
            RemoteModelFile("text_encoder/te_vl_llm_config.json", 6386L, null),
        )
        private val turbo = listOf(
            RemoteModelFile("dit_turbo.mnn", 1207336L, "bb22bff491631e8ab25cde91b45da5a5159da87389c516d6bdc607fc570a1434"),
            RemoteModelFile("dit_turbo.mnn.weight", 5158541918L, "d3a3db3f50da01da23c152c2ac5b4fe45a184d5bc44e34a5ae0ab11474fcd9d2"),
        )
    }
}
