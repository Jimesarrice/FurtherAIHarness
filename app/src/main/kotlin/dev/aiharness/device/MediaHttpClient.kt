package dev.aiharness.device

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

internal class MediaHttpException(
    val status: Int,
    val providerCode: String?,
    val detail: String? = null,
    val requestId: String? = null,
) : IOException("媒体服务 HTTP $status${providerCode?.let { "（$it）" }.orEmpty()}")

internal enum class MediaRequestPhase { CONNECT, UPLOAD, RESPONSE_HEADERS, RESPONSE_BODY }

internal enum class MediaTransportProblem(val description: String) {
    DNS("无法解析供应商域名"),
    CONNECT("无法连接到供应商"),
    TLS("HTTPS 连接校验失败"),
    TIMEOUT("等待供应商超时"),
    CONNECTION_LOST("与供应商的连接中断"),
    NOT_JSON("供应商回复不是 JSON 对象"),
    RESPONSE_TOO_LARGE("供应商回复超过应用的大小限制"),
}

internal class MediaTransportException(
    val problem: MediaTransportProblem,
    val phase: MediaRequestPhase,
    val status: Int? = null,
    val requestId: String? = null,
) : IOException(problem.description) {
    val beforeUpload: Boolean get() = phase == MediaRequestPhase.CONNECT
}

/** Authenticated API calls never follow redirects. Asset downloads use no credentials. */
@Singleton
open class MediaHttpClient @Inject constructor() {
    private val workers = Executors.newFixedThreadPool(3)

    @OptIn(ExperimentalSerializationApi::class)
    open suspend fun json(url: String, key: String, body: JsonObject? = null, async: Boolean = false): JsonObject =
        request(url) { connection, active ->
            var phase = MediaRequestPhase.CONNECT
            var status: Int? = null
            var requestId: String? = null
            try {
                connection.requestMethod = if (body == null) "GET" else "POST"
                connection.setRequestProperty("Authorization", "Bearer $key")
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("User-Agent", "AndroidAIHarness/1.9")
                if (async) connection.setRequestProperty("X-DashScope-Async", "enable")
                val payload = body?.toString()?.toByteArray(Charsets.UTF_8)
                if (payload != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.setFixedLengthStreamingMode(payload.size)
                }
                connection.connect()
                if (payload != null) {
                    phase = MediaRequestPhase.UPLOAD
                    connection.outputStream.use { it.write(payload) }
                }
                phase = MediaRequestPhase.RESPONSE_HEADERS
                status = connection.responseCode
                requestId = sequenceOf("X-Request-ID", "X-Trace-ID", "Request-ID", "X-New-API-Request-ID")
                    .mapNotNull { name -> safeIdentifier(connection.getHeaderField(name), key, 128) }.firstOrNull()
                phase = MediaRequestPhase.RESPONSE_BODY
                if (status !in 200..299) {
                    val response = runCatching { readError(connection.errorStream, active) }.getOrNull()
                    throw MediaHttpException(status, providerErrorCode(response, key),
                        redactProviderDiagnostic(response?.let(::providerErrorDetail), key),
                        requestId ?: providerRequestId(response, key))
                }
                val responseLimit = if (payload != null && connection.url.path.contains("/images/")) IMAGE_RESPONSE_LIMIT else JSON_LIMIT
                val response = connection.inputStream.use { input ->
                    Json.decodeFromStream<JsonElement>(LimitedResponse(input, responseLimit, active))
                }
                response as? JsonObject ?: throw MediaTransportException(MediaTransportProblem.NOT_JSON, phase, status, requestId)
            } catch (failure: MediaHttpException) {
                throw failure
            } catch (failure: MediaTransportException) {
                throw failure
            } catch (failure: Exception) {
                val problem = when (failure) {
                    is UnknownHostException -> MediaTransportProblem.DNS
                    is ConnectException -> MediaTransportProblem.CONNECT
                    is SSLException -> MediaTransportProblem.TLS
                    is SocketTimeoutException -> MediaTransportProblem.TIMEOUT
                    is ResponseLimitExceeded -> MediaTransportProblem.RESPONSE_TOO_LARGE
                    is SerializationException -> MediaTransportProblem.NOT_JSON
                    is IOException -> MediaTransportProblem.CONNECTION_LOST
                    else -> throw failure
                }
                throw MediaTransportException(problem, phase, status, requestId)
            }
        }

    private fun readError(input: InputStream?, active: () -> Boolean): JsonObject? = input?.use {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (output.size() < ERROR_LIMIT && active()) {
            val size = it.read(buffer, 0, minOf(buffer.size, ERROR_LIMIT - output.size()))
            if (size < 0) break
            output.write(buffer, 0, size)
        }
        Json.parseToJsonElement(output.toString(Charsets.UTF_8.name())) as? JsonObject
    }

    private class ResponseLimitExceeded : IOException()

    private class LimitedResponse(input: InputStream, private val limit: Int, private val active: () -> Boolean) : FilterInputStream(input) {
        private var received = 0

        private fun checkRead(size: Int) {
            if (size <= 0) return
            received += size
            if (received > limit) throw ResponseLimitExceeded()
        }

        override fun read(): Int {
            if (!active()) throw IOException("Request cancelled")
            return super.read().also { checkRead(if (it == -1) 0 else 1) }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!active()) throw IOException("Request cancelled")
            return super.read(buffer, offset, length).also(::checkRead)
        }
    }

    private class DownloadRedirect(val location: String) : RuntimeException()

    open suspend fun download(url: String, destination: File): Long {
        var current = url
        repeat(6) { hop ->
            try {
                if (hop > 0) dev.aiharness.core.engine.OutboundPrivacy.check(
                    dev.aiharness.core.engine.OutboundRecipient.endpoint("media_download", current, originOnly = true,
                        requiresFreshConsent = true),
                    dev.aiharness.core.engine.fingerprint(current), setOf(dev.aiharness.core.engine.LocalContentSource.CLOUD_FILES),
                )
                return request(current) { connection, active ->
                    val code = connection.responseCode
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        check(hop < 5) { "媒体下载重定向次数过多" }
                        val location = connection.getHeaderField("Location") ?: error("媒体下载重定向缺少地址")
                        throw DownloadRedirect(URL(connection.url, location).toString())
                    }
                    check(code in 200..299) { "媒体文件下载 HTTP $code" }
                    val type = connection.contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
                    check(type.startsWith("image/") || type.startsWith("video/") || type in BINARY_TYPES) { "供应商下载链接未返回媒体文件" }
                    check(connection.contentLengthLong <= MAX_DOWNLOAD) { "生成结果超过512MB" }
                    connection.inputStream.use { input ->
                        destination.outputStream().use { output ->
                            val buffer = ByteArray(65536)
                            var count = 0L
                            while (true) {
                                check(active()) { "下载已取消" }
                                val size = input.read(buffer)
                                if (size < 0) break
                                count += size
                                check(count <= MAX_DOWNLOAD) { "生成结果超过512MB" }
                                output.write(buffer, 0, size)
                            }
                            count
                        }
                    }
                }
            } catch (redirect: DownloadRedirect) {
                current = redirect.location
            } catch (failure: Throwable) {
                destination.delete()
                throw failure
            }
        }
        error("媒体下载重定向次数过多")
    }

    /** Test seam for HTTP status/timeout simulations. Validate the URL before opening it. */
    internal open fun connection(url: URL): HttpURLConnection = url.openConnection() as HttpURLConnection

    private suspend fun <T> request(raw: String, block: (HttpURLConnection, () -> Boolean) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val uri = URI(raw)
            require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null) { "仅支持无内嵌凭据的 HTTPS 地址" }
            val connection = connection(uri.toURL())
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 20_000
            connection.readTimeout = if (uri.path.contains("/images/")) 360_000 else 180_000
            val future = workers.submit {
                try {
                    val result = block(connection) { continuation.isActive }
                    if (continuation.isActive) continuation.resume(result)
                } catch (error: Throwable) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                } finally {
                    connection.disconnect()
                }
            }
            continuation.invokeOnCancellation { connection.disconnect(); future.cancel(true) }
        }

    private companion object {
        const val JSON_LIMIT = 4 * 1024 * 1024
        const val IMAGE_RESPONSE_LIMIT = 32 * 1024 * 1024
        const val ERROR_LIMIT = 64 * 1024
        const val MAX_DOWNLOAD = 512L * 1024 * 1024
        val BINARY_TYPES = setOf("", "application/octet-stream", "binary/octet-stream", "application/force-download")
    }
}
