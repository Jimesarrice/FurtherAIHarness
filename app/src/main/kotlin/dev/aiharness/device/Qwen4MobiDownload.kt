package dev.aiharness.device

import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Each root must directly contain both model directories. Omit sources that are unavailable. */
data class Qwen4DownloadSources(
    val modelScope: String? = null,
    val hfMirror: String? = null,
    val huggingFace: String? = null,
) {
    internal fun roots(): List<HttpUrl> = listOfNotNull(modelScope, hfMirror, huggingFace)
        .map { value ->
            val uri = runCatching { URI(value) }.getOrNull()
            require(uri?.scheme.equals("https", ignoreCase = true) && uri?.host != null &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
                "Qwen4 下载源须为明确的 HTTPS 模型根地址，不含账号、查询参数或片段。"
            }
            val url = requireNotNull(value.toHttpUrlOrNull()) { "Qwen4 下载源地址无效。" }
            url.newBuilder().encodedPath(url.encodedPath.trimEnd('/') + "/").build()
        }
        .distinct()
        .also { require(it.isNotEmpty()) { "尚未配置可用的 Qwen4 HTTPS 下载源。" } }

    companion object {
        val DEFAULT = Qwen4DownloadSources(
            modelScope = "https://www.modelscope.cn/models/fengerhu1/Qwen4-35B-A3B-gguf-hexagon-q2k/resolve/16ea4129ca3ff78c72f378b7699ffecdd4f722ca/",
        )
    }
}

/** Downloaded bytes include saved partial files. Verification or a full retry may reduce the count. */
data class Qwen4DownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val completedFiles: Int,
    val totalFiles: Int,
    val currentFile: String? = null,
    val source: String? = null,
)

data class Qwen4DownloadSpace(
    val cachedBytes: Long,
    val totalBytes: Long,
    val requiredFreeBytes: Long,
    val availableBytes: Long,
)

internal class Qwen4MobiDownloader(
    private val model: Qwen4MobiModel,
    private val reserve: Long,
    client: OkHttpClient = OkHttpClient(),
) {
    private val http = client.newBuilder()
        .followRedirects(true)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val stage get() = File(model.storageDir, STAGE)

    fun preflight() {
        if (model.ready()) return
        model.checkInstallTarget()
        checkSpace(entries())
    }

    fun space(): Qwen4DownloadSpace {
        val cached = entries().sumOf { it.bytes }
        val required = if (model.ready()) 0L else model.sizeBytes - cached + reserve
        return Qwen4DownloadSpace(cached, model.sizeBytes, required, model.storageDir.usableSpace)
    }

    fun partial(): Qwen4DownloadProgress? {
        if (!Files.exists(stage.toPath(), NOFOLLOW_LINKS)) return null
        // Expose damaged staging for cleanup while preflight reports the underlying error.
        val existing = runCatching(::entries).getOrElse { return progress(0L, 0) }
        return progress(existing.sumOf { it.bytes }, existing.count { it.complete })
    }

    fun deletePartial(): Boolean {
        if (!Files.exists(stage.toPath(), NOFOLLOW_LINKS)) return false
        discardQwen4Tree(stage)
        return true
    }

    suspend fun download(roots: List<HttpUrl>, onProgress: (Qwen4DownloadProgress) -> Unit) {
        if (model.ready()) {
            onProgress(progress(model.sizeBytes, model.parts.size))
            return
        }
        model.checkInstallTarget()
        val context = currentCoroutineContext()
        context.ensureActive()
        val existing = entries()
        checkSpace(existing)
        ensureDirectory(stage)
        var downloaded = existing.sumOf { it.bytes }
        var completed = existing.count { it.complete }
        var lastUpdate = System.nanoTime()
        onProgress(progress(downloaded, completed))
        val buffer = ByteArray(256 * 1024)

        for ((index, part) in model.parts.withIndex()) {
            context.ensureActive()
            val target = File(stage, part.path)
            val parent = checkNotNull(target.parentFile)
            ensureDirectory(parent)
            val partial = File(parent, target.name + ".part")
            var counted = existing[index]
            fun report(bytes: Long, verified: Boolean, source: String? = null, force: Boolean = false) {
                downloaded += bytes - counted.bytes
                if (verified != counted.complete) completed += if (verified) 1 else -1
                counted = StoredPart(bytes, verified)
                val now = System.nanoTime()
                if (force || now - lastUpdate >= PROGRESS_INTERVAL_NANOS) {
                    lastUpdate = now
                    onProgress(progress(downloaded, completed, part.path, source))
                }
            }

            report(counted.bytes, counted.complete, force = true)
            if (target.regularSize() != null) {
                if (verified(target, part, buffer, context::ensureActive)) {
                    Files.deleteIfExists(partial.toPath())
                    continue
                }
                Files.delete(target.toPath())
            }
            val partialBytes = partial.regularSize() ?: 0L
            if (partialBytes >= part.bytes) {
                if (verified(partial, part, buffer, context::ensureActive)) {
                    commitPart(partial, target, context::ensureActive)
                    report(part.bytes, true, force = true)
                    continue
                }
                Files.delete(partial.toPath())
            }
            val host = downloadPart(part, partial, roots, buffer) { bytes, source, force ->
                report(bytes, false, source, force)
            }
            commitPart(partial, target, context::ensureActive)
            report(part.bytes, true, host, force = true)
        }
        context.ensureActive()
        model.publish(stage, context::ensureActive)
        onProgress(progress(model.sizeBytes, model.parts.size))
    }

    private suspend fun downloadPart(
        part: Qwen4MobiModel.Part,
        partial: File,
        roots: List<HttpUrl>,
        buffer: ByteArray,
        report: (Long, String, Boolean) -> Unit,
    ): String {
        val context = currentCoroutineContext()
        var lastFailure: IOException? = null
        for (root in roots) {
            context.ensureActive()
            val url = root.newBuilder().addPathSegments(part.path).build()
            val initialOffset = partial.regularSize() ?: 0L
            model.checkSpace(part.bytes - initialOffset, reserve)
            report(initialOffset, root.host, true)
            try {
                val update = { bytes: Long -> report(bytes, root.host, false) }
                val reusedPrefix = try {
                    fetch(url, part, partial, initialOffset, buffer, update)
                } catch (_: RangeUnavailable) {
                    // Retry a rejected range from zero once, retaining the prefix until a valid response arrives.
                    fetch(url, part, partial, 0L, buffer, update)
                }
                if (verified(partial, part, buffer, context::ensureActive)) return root.host
                if (reusedPrefix) {
                    Files.delete(partial.toPath())
                    report(0L, root.host, true)
                    model.checkSpace(part.bytes, reserve)
                    fetch(url, part, partial, 0L, buffer, update)
                    if (verified(partial, part, buffer, context::ensureActive)) return root.host
                }
                Files.delete(partial.toPath())
                report(0L, root.host, true)
                throw SourceFailure("文件 SHA-256 不匹配")
            } catch (e: SourceFailure) {
                context.ensureActive()
                lastFailure = e
            }
        }
        val hosts = roots.joinToString(" → ") { it.host }
        throw IOException("无法下载 ${part.path}（$hosts）：${lastFailure?.message}", lastFailure)
    }

    private suspend fun fetch(
        url: HttpUrl,
        part: Qwen4MobiModel.Part,
        partial: File,
        initialOffset: Long,
        buffer: ByteArray,
        update: (Long) -> Unit,
    ): Boolean {
        var offset = initialOffset
        var reusedPrefix = offset > 0L
        while (offset < part.bytes) {
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity").apply {
                if (offset > 0L) header("Range", "bytes=$offset-")
            }.build()
            val saved = suspendCancellableCoroutine<SavedSegment> { continuation ->
                val call = http.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                try {
                    continuation.context.ensureActive()
                    val saved = remoteIo { call.execute() }.use { response ->
                        save(response, offset, part.bytes, partial, buffer, continuation.context::ensureActive, update)
                    }
                    continuation.resume(saved)
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
            check(saved.nextOffset > offset) { "Qwen4 下载分段无进展。" }
            offset = saved.nextOffset
            if (saved.restarted) reusedPrefix = false
        }
        return reusedPrefix
    }

    private fun save(
        response: Response,
        offset: Long,
        total: Long,
        partial: File,
        buffer: ByteArray,
        checkActive: () -> Unit,
        update: (Long) -> Unit,
    ): SavedSegment {
        val start: Long
        val end: Long
        when (response.code) {
            200 -> {
                start = 0L
                end = total - 1
            }
            206 -> {
                val match = CONTENT_RANGE.matchEntire(response.header("Content-Range").orEmpty())
                    ?: throw SourceFailure("无效的 Content-Range")
                start = match.groupValues[1].toLongOrNull() ?: throw SourceFailure("无效的 Content-Range")
                end = match.groupValues[2].toLongOrNull() ?: throw SourceFailure("无效的 Content-Range")
                if (start != offset || end !in start until total || match.groupValues[3].toLongOrNull() != total) {
                    throw SourceFailure("断点响应与模型文件大小不符")
                }
            }
            416 -> if (offset > 0L) throw RangeUnavailable() else throw SourceFailure("HTTP 416")
            else -> throw SourceFailure("HTTP ${response.code}")
        }
        val encoding = response.header("Content-Encoding")
        if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
            throw SourceFailure("模型文件响应使用了不支持的编码")
        }
        val body = response.body ?: throw SourceFailure("模型文件响应为空")
        val declared = body.contentLength()
        val expected = end - start + 1
        if (declared != -1L && declared != expected) throw SourceFailure("模型文件响应大小不符")
        checkActive()
        val mode = if (start == 0L) TRUNCATE_EXISTING else APPEND
        return FileChannel.open(partial.toPath(), CREATE, WRITE, mode, NOFOLLOW_LINKS).use { channel ->
            val output = Channels.newOutputStream(channel)
            val input = body.byteStream()
            var written = 0L
            update(start)
            while (written < expected) {
                checkActive()
                val count = remoteIo { input.read(buffer, 0, minOf(expected - written, buffer.size.toLong()).toInt()) }
                if (count == -1) throw SourceFailure("模型文件传输中断")
                checkActive()
                output.write(buffer, 0, count)
                written += count
                update(start + written)
            }
            checkActive()
            // Overlong bodies must not turn into a resumable, apparently complete file.
            if (remoteIo { input.read() } != -1) {
                channel.truncate(start)
                throw SourceFailure("模型文件响应超出清单大小")
            }
            SavedSegment(start + written, start < offset)
        }
    }

    private fun commitPart(partial: File, target: File, checkActive: () -> Unit) {
        checkActive()
        FileChannel.open(partial.toPath(), WRITE, NOFOLLOW_LINKS).use { it.force(true) }
        checkActive()
        Files.move(partial.toPath(), target.toPath(), ATOMIC_MOVE)
    }

    private fun verified(file: File, part: Qwen4MobiModel.Part, buffer: ByteArray, checkActive: () -> Unit): Boolean {
        if (file.regularSize() != part.bytes) return false
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count == -1) break
                bytes += count
                if (bytes > part.bytes) return false
                digest.update(buffer, 0, count)
            }
        }
        return bytes == part.bytes && digest.digest().toHex() == part.digest
    }

    private fun entries(): List<StoredPart> {
        val dir = stage
        if (!dir.directoryIfPresent()) return List(model.parts.size) { StoredPart(0L, false) }
        return model.parts.map { part ->
            val target = File(dir, part.path)
            val parent = checkNotNull(target.parentFile)
            if (!parent.directoryIfPresent()) return@map StoredPart(0L, false)
            if (target.regularSize() == part.bytes) return@map StoredPart(part.bytes, true)
            val cached = File(parent, target.name + ".part").regularSize() ?: 0L
            StoredPart(if (cached <= part.bytes) cached else 0L, false)
        }
    }

    private fun checkSpace(existing: List<StoredPart>) = model.checkSpace(model.sizeBytes - existing.sumOf { it.bytes }, reserve)

    private fun progress(bytes: Long, completed: Int, file: String? = null, host: String? = null) =
        Qwen4DownloadProgress(bytes, model.sizeBytes, completed, model.parts.size, file, host)

    private fun ensureDirectory(dir: File) {
        if (!dir.directoryIfPresent()) Files.createDirectory(dir.toPath())
    }

    private fun File.directoryIfPresent(): Boolean {
        val attrs = attributes() ?: return false
        check(attrs.isDirectory) { "Qwen4 暂存目录不安全：$name" }
        return true
    }

    private fun File.regularSize(): Long? {
        val attrs = attributes() ?: return null
        check(attrs.isRegularFile) { "Qwen4 暂存文件不安全：$name" }
        return attrs.size()
    }

    private fun File.attributes(): BasicFileAttributes? = try {
        Files.readAttributes(toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private inline fun <T> remoteIo(action: () -> T): T = try {
        action()
    } catch (e: IOException) {
        throw SourceFailure("网络连接或读取中断", e)
    }

    private data class StoredPart(val bytes: Long, val complete: Boolean)
    private data class SavedSegment(val nextOffset: Long, val restarted: Boolean)
    private open class SourceFailure(message: String, cause: IOException? = null) : IOException(message, cause)
    private class RangeUnavailable : SourceFailure("HTTP 416")

    private companion object {
        const val STAGE = ".qwen4-mobi-download"
        val CONTENT_RANGE = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
        val PROGRESS_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(200)
    }
}
