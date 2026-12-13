package dev.aiharness.device

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Pinned release data is shipped with the app; a downloaded checksum file cannot replace it. */
object DevelopmentDownloads {
    private val manifest get() = DownloadManifests.requireLoaded()
    val TOOLCHAIN_URL get() = manifest.toolchain.sources.first().url
    val TOOLCHAIN_SHA256 get() = manifest.toolchain.sha256
    val LEGACY_TOOLCHAIN_SHA256 get() = checkNotNull(manifest.toolchain.legacySha256)
    val SOURCES_URL get() = manifest.links.getValue("sources")
    val CHECKSUMS_URL get() = manifest.links.getValue("checksums")
    val NATIVE_URL get() = manifest.links.getValue("native")
    val TERMUX_URL get() = manifest.termux.sources.first().url
    val TERMUX_MIRROR_URL get() = manifest.termux.sources.single { it.mirror == DownloadMirror.SELF_HOSTED }.url
    val TERMUX_CHECKSUMS_URL get() = manifest.links.getValue("termuxChecksums")
    val TERMUX_SHA256 get() = manifest.termux.sha256
    val TERMUX_PAGE get() = manifest.links.getValue("termuxPage")

    data class Spec(
        val id: String,
        val url: String,
        val expectedSha256: String?,
        val maxBytes: Long = manifest.toolchain.maxBytes,
        val fallbackUrls: List<String> = emptyList(),
    )

    val termux: Spec get() = manifest.termux.let { release ->
        Spec("termux", release.sources.first().url, release.sha256, release.maxBytes, release.sources.drop(1).map { it.url })
    }

    fun normalize(raw: String) = raw.trim().substringBefore('#')

    fun toolchain(raw: String): Spec {
        val url = normalize(raw)
        validateToolchainUrl(url)
        val release = manifest.toolchain
        val source = release.sources.first()
        val pinned = url == source.url || url == source.httpFallback
        return Spec("aih-toolchain", if (pinned) source.url else url, release.sha256.takeIf { pinned }, release.maxBytes)
    }

    fun validateToolchainUrl(raw: String) {
        val url = normalize(raw)
        val uri = DownloadTransport.uri(url)
        require(uri.scheme == "https" || url == manifest.toolchain.sources.first().httpFallback) {
            "使用HTTPS地址，或内置的发布者直链（固定SHA-256，优先HTTPS）"
        }
    }

    fun sha256(file: File): String = FileDigest.sha256(file)

    internal fun verifyHash(file: File, expected: String?) {
        require(file.isFile && file.length() > 0) { "DOWNLOAD_EMPTY" }
        if (expected != null) verifyDigest(sha256(file), expected)
    }

    private class LegacyToolchainException : IllegalArgumentException(
        "TOOLCHAIN_RELEASE_NOT_PUBLISHED：下载服务器仍提供旧版1.0.0，请发布者上传工具链1.0.1后再下载；也可覆盖安装本次交付的同签名1.0.1 APK。不要反复重试或卸载清数据。",
    )

    internal fun verifyDigest(digest: String, expected: String) {
        if (expected == TOOLCHAIN_SHA256 && digest.equals(LEGACY_TOOLCHAIN_SHA256, ignoreCase = true)) {
            throw LegacyToolchainException()
        }
        require(digest.equals(expected, ignoreCase = true)) { "DOWNLOAD_SHA256_MISMATCH：文件与APP内置发布校验值不符，请勿安装" }
    }

    private val mutex = Mutex()

    /** Only acquisition/validation failures may try another source; cancellation and local publication failures propagate. */
    suspend fun fetch(
        spec: Spec,
        directory: File,
        progress: (String) -> Unit = {},
        verify: (File) -> Unit = {},
        connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ): File = withContext(Dispatchers.IO) {
        mutex.withLock {
            val config = manifest
            val release = when (spec.id) {
                "aih-toolchain" -> config.toolchain
                "termux" -> config.termux
                else -> error("DOWNLOAD_UNKNOWN_PACKAGE")
            }
            currentCoroutineContext().ensureActive()
            directory.mkdirs()
            val target = File(directory, "${spec.id}.apk")
            if (spec.expectedSha256 != null && target.isFile) {
                try {
                    verifyHash(target, spec.expectedSha256)
                    verify(target)
                    currentCoroutineContext().ensureActive()
                    progress("已复用经过SHA-256和身份验证的安装包")
                    return@withLock target
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Stale/bad cache: leave it untouched until a verified replacement is ready.
                }
            }
            val urls = (listOf(spec.url) + spec.fallbackUrls).map(::normalize).distinct()
            require(urls.size <= 3 && (spec.fallbackUrls.isEmpty() || spec.expectedSha256 != null)) {
                "DOWNLOAD_FALLBACK_REQUIRES_PINNED_HASH"
            }
            val attempts = urls.flatMap { url ->
                val pinned = release.sources.firstOrNull { it.url == url && release.sha256 == spec.expectedSha256 }
                if (pinned != null) DownloadTransport.attempts(pinned, trusted = true) else listOf(DownloadTransport.Attempt(url))
            }
            val failures = mutableListOf<Exception>()
            for ((index, attempt) in attempts.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (index > 0) progress("上一下载源失败，自动切换备用下载源：${attempt.url}")
                val part = File(directory, "${spec.id}-${UUID.randomUUID()}.part")
                try {
                    try {
                        acquire(spec, attempt, part, progress, verify, connect)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: LegacyToolchainException) {
                        // The server supplied the known old release, not a connectivity failure.
                        progress("下载失败：${e.message}")
                        throw e
                    } catch (e: Exception) {
                        failures += e
                        continue
                    }
                    currentCoroutineContext().ensureActive()
                    Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    progress("下载并验证完成 · 来源 ${URL(attempt.url).host} · SHA-256 ${sha256(target)}")
                    return@withLock target
                } finally {
                    part.delete()
                }
            }
            val failure = if (failures.size == 1) failures.single() else IllegalStateException(
                "DOWNLOAD_ALL_SOURCES_FAILED：" + failures.joinToString("；") { it.message.orEmpty() },
                failures.lastOrNull(),
            )
            progress("下载失败：${failure.message}")
            throw failure
        }
    }

    private suspend fun acquire(
        spec: Spec,
        attempt: DownloadTransport.Attempt,
        part: File,
        progress: (String) -> Unit,
        verify: (File) -> Unit,
        connect: (URL) -> HttpURLConnection,
    ) {
        val connection = DownloadTransport.open(attempt.url, attempt.pinnedHttpFallback, connect) {
            it.connectTimeout = 20_000
            it.readTimeout = 30_000
            it.setRequestProperty("Accept", "application/vnd.android.package-archive,application/octet-stream")
            it.setRequestProperty("Accept-Encoding", "identity")
            it.setRequestProperty("User-Agent", "AndroidAIHarness/1.7.2")
        }
        var size = 0L
        var lastMiB = -1L
        try {
            val code = connection.responseCode
            require(code == 200) { "DOWNLOAD_HTTP_$code" }
            val declared = connection.contentLengthLong
            require(declared <= spec.maxBytes) { "DOWNLOAD_TOO_LARGE" }
            connection.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(65_536)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        require(size <= spec.maxBytes) { "DOWNLOAD_TOO_LARGE" }
                        output.write(buffer, 0, count)
                        if (size / 1_048_576 != lastMiB) {
                            lastMiB = size / 1_048_576
                            val total = if (declared > 0) " / ${declared / 1_048_576} MiB" else ""
                            progress("下载 ${spec.id}（${URL(attempt.url).host}）：$lastMiB MiB$total")
                        }
                    }
                }
            }
            require(declared < 0 || declared == size) { "DOWNLOAD_TRUNCATED" }
        } finally {
            connection.disconnect()
        }
        currentCoroutineContext().ensureActive()
        progress("验证安装包SHA-256与身份…")
        verifyHash(part, spec.expectedSha256)
        currentCoroutineContext().ensureActive()
        verify(part)
    }
}
