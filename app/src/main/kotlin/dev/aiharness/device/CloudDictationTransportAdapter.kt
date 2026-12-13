package dev.aiharness.device

import dev.aiharness.device.CloudDictationRecipientBinding.EffectiveRequest
import dev.aiharness.device.CloudDictationRequestHandoff.BoundTransport
import dev.aiharness.device.CloudDictationUploadGate.RouteKind
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

/** Unwired SP19C transport. No resolver, credential reader or legacy online-audio client. */
internal class CloudDictationTransportAdapter private constructor(private val calls: Call.Factory) {
    /** Caller attests the bearer belongs to this exact snapshot, including its opaque revision. */
    class BoundBearer(val target: EffectiveRequest, val token: String) {
        override fun toString(): String = "BoundBearer(redacted)"
    }

    /** Returns null for unsupported/unsafe targets or mismatched credentials. Does not start I/O. */
    fun bind(target: EffectiveRequest, bearer: BoundBearer): BoundTransport? {
        // EffectiveRequest equality includes reference equality of the opaque CredentialIdentity.
        if (bearer.target != target || bearer.token.length !in 1..4096 || !BEARER.matches(bearer.token)) return null
        val url = exactHttpsUrl(target.requestUrl) ?: return null
        val model = when (target.routeDiscriminator) {
            OPENAI_MULTIPART -> {
                if (target.routeKind != RouteKind.MODEL || !url.encodedPath.endsWith("/v1/audio/transcriptions") ||
                    target.modelOrOperation.length !in 1..256 || !MODEL.matches(target.modelOrOperation) ||
                    "//" in target.modelOrOperation
                ) return null
                target.modelOrOperation
            }
            DEEPSEEK_MULTIPART -> {
                if (target.routeKind != RouteKind.FIXED_OPERATION || target.modelOrOperation != DEEPSEEK_ASR ||
                    !url.encodedPath.endsWith("/v1/tools/asr")
                ) return null
                null
            }
            else -> return null
        }
        // The one-shot binding owns this closure (and its bearer) only until send or discard.
        return BoundTransport(target) { _, pcm -> transmit(url, model, bearer.token, pcm) }
    }

    private suspend fun transmit(url: HttpUrl, model: String?, token: String, pcm: ByteArray): String {
        if (pcm.size !in 2..CloudDictationRequestHandoff.MAX_PCM_BYTES || pcm.size % 2 != 0) throw failed()
        val file = WavBody(pcm)
        try {
            val multipart = MultipartBody.Builder().setType(MultipartBody.FORM).apply {
                if (model != null) addFormDataPart("model", model)
                addFormDataPart("file", "utterance.wav", file)
            }.build()
            val request = Request.Builder().url(url).header("Authorization", "Bearer $token")
                .post(OneShotMultipart(multipart)).build()
            currentCoroutineContext().ensureActive()
            return awaitText(calls.newCall(request), file)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw failed()
        } finally {
            file.discard()
        }
    }

    private suspend fun awaitText(call: Call, file: WavBody): String = suspendCancellableCoroutine { waiting ->
        // A late OkHttp callback must not keep the caller's coroutine (and borrowed PCM) alive.
        val delivery = AtomicReference(waiting)
        fun abort() {
            try {
                call.cancel()
            } catch (_: Exception) {
                // Cancellation/cleanup must not surface an exception from the HTTP stack.
            } finally {
                file.discard()
            }
        }
        waiting.invokeOnCancellation {
            delivery.set(null)
            abort()
        }
        if (!waiting.isActive) return@suspendCancellableCoroutine
        try {
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    delivery.getAndSet(null)?.resumeWithException(failed())
                }

                override fun onResponse(call: Call, response: Response) {
                    val text = try {
                        val body = response.body ?: throw failed()
                        body.use {
                            // No body crosses dispatch back to the owner; Call.cancel interrupts real I/O.
                            if (delivery.get()?.isActive != true) return
                            readText(response)
                        }
                    } catch (cancelled: CancellationException) {
                        delivery.getAndSet(null)?.cancel(cancelled)
                        return
                    } catch (_: Exception) {
                        delivery.getAndSet(null)?.resumeWithException(failed())
                        return
                    }
                    // Prompt cancellation also wins after this dispatch is posted.
                    delivery.getAndSet(null)?.resume(text)
                }
            })
        } catch (failure: Exception) {
            val active = delivery.getAndSet(null)
            if (failure is CancellationException) {
                active?.cancel(failure) // Runs the cancellation handler above.
            } else {
                abort()
                active?.resumeWithException(failed())
            }
        }
    }

    // OkHttp 4.12 can follow up on a 503 Retry-After: 0 even with connection retries disabled.
    // The outer body (not just a part) must report one-shot, including for response-driven follow-ups.
    private class OneShotMultipart(private val delegate: MultipartBody) : RequestBody() {
        override fun isOneShot() = true
        override fun contentType() = delegate.contentType()
        override fun contentLength() = delegate.contentLength()
        override fun writeTo(sink: BufferedSink) = delegate.writeTo(sink)
    }

    // Copy only the bounded WAV (44-byte header + at most 320,000 bytes). The original PCM is
    // never reachable from Call/callback. Discard pending bytes on cancel; if a writer already
    // took ownership, only it may wipe the copy, after writeTo returns/unwinds.
    private class WavBody(pcm: ByteArray) : RequestBody() {
        private val wav = AtomicReference(
            ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + pcm.size)
                .put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
                .putShort(1).putShort(1).putInt(16_000).putInt(32_000)
                .putShort(2).putShort(16).put("data".toByteArray(Charsets.US_ASCII))
                .putInt(pcm.size).put(pcm).array(),
        )
        private val size = (44 + pcm.size).toLong()

        override fun contentType() = WAV
        override fun contentLength() = size
        override fun writeTo(sink: BufferedSink) {
            val bytes = wav.getAndSet(null) ?: throw failed()
            try {
                sink.write(bytes)
            } finally {
                bytes.fill(0)
            }
        }

        fun discard() { wav.getAndSet(null)?.fill(0) }
    }

    companion object {
        const val OPENAI_MULTIPART = "openai-asr-multipart"
        const val DEEPSEEK_MULTIPART = "deepseek-asr-multipart"
        const val DEEPSEEK_ASR = "deepseek-asr"

        private const val MAX_JSON_BYTES = 64L * 1024
        private const val MAX_TEXT_CHARS = 8_192
        private const val MAX_JSON_DEPTH = 32
        private val WAV = "audio/wav".toMediaType()
        private val BEARER = Regex("[A-Za-z0-9._~+/-]+=*")
        private val MODEL = Regex("[A-Za-z0-9][A-Za-z0-9._:/-]*")
        private val PATH = Regex("/[A-Za-z0-9._~/-]+")

        fun create() = CloudDictationTransportAdapter(dedicatedClient())
        fun forTesting(calls: Call.Factory) = CloudDictationTransportAdapter(calls)

        internal fun dedicatedClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.HTTP_1_1)) // No cross-origin HTTP/2 connection coalescing.
            .callTimeout(60, TimeUnit.SECONDS)
            .build()

        private fun exactHttpsUrl(raw: String): HttpUrl? {
            if (raw.length !in 1..2048) return null
            val uri = try { URI(raw) } catch (_: java.net.URISyntaxException) { return null }
            if (uri.scheme != "https" || uri.host == null || uri.rawUserInfo != null ||
                uri.rawQuery != null || uri.rawFragment != null || !PATH.matches(uri.rawPath) || "//" in uri.rawPath
            ) return null
            // Reject normalization, even for an equivalent origin. Send this exact HttpUrl object.
            return raw.toHttpUrlOrNull()?.takeIf { it.toString() == raw }
        }

        private fun readText(response: Response): String {
            if (!response.isSuccessful) throw failed() // Never read or surface a provider error body.
            val body = response.body ?: throw failed()
            if (body.contentLength() > MAX_JSON_BYTES) throw failed()
            val source = body.source()
            // Probe one byte above the limit, even for unknown or dishonest Content-Length.
            if (source.request(MAX_JSON_BYTES + 1)) throw failed()
            val json = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(source.readByteArray())).toString()
            checkJsonDepth(json)
            val root = Json.parseToJsonElement(json) as? JsonObject ?: throw failed()
            val text = root["text"] as? JsonPrimitive ?: throw failed()
            if (!text.isString || text.content.length !in 1..MAX_TEXT_CHARS || text.content.isBlank()) throw failed()
            return text.content
        }

        // Keep nesting bounded before parsing either the transcript or unknown sibling fields.
        private fun checkJsonDepth(json: String) {
            var depth = 0
            var quoted = false
            var escaped = false
            for (c in json) {
                if (quoted) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == '"') quoted = false
                } else when (c) {
                    '"' -> quoted = true
                    '{', '[' -> if (++depth > MAX_JSON_DEPTH) throw failed()
                    '}', ']' -> if (--depth < 0) throw failed()
                }
            }
        }

        private fun failed() = IOException("Cloud dictation request failed")
    }
}
