package dev.aiharness.engine.cloud

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 在线语音：
 * - OpenAI 兼容：`/audio/transcriptions` 与 `/audio/speech`；
 * - DeepSeek 全家桶：`/v1/tools/asr`（multipart）与 `/v1/tools/tts`（JSON，wav 流）。
 * 两者字段不同，由调用方按 Base URL 选择。
 */
class OnlineAudioApi {
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun transcribe(
        baseUrl: String,
        apiKey: String,
        model: String,
        audio: ByteArray,
        fileName: String,
        mimeType: String,
    ): String = withContext(Dispatchers.IO) {
        require(audio.isNotEmpty()) { "音频为空" }
        require(audio.size <= 20 * 1024 * 1024) { "音频超过 20MB" }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart(
                "file",
                fileName,
                audio.toRequestBody(mimeType.ifBlank { "application/octet-stream" }.toMediaType()),
            )
            .build()
        val request = Request.Builder()
            .url(endpoint(baseUrl, "/audio/transcriptions"))
            .header("Authorization", "Bearer $apiKey")
            .post(body)
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("语音转写 HTTP ${response.code}：${text.take(300)}")
            }
            val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            root?.get("text")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: throw IOException("语音转写返回为空")
        }
    }

    suspend fun synthesize(
        baseUrl: String,
        apiKey: String,
        model: String,
        voice: String,
        text: String,
    ): ByteArray = withContext(Dispatchers.IO) {
        require(text.isNotBlank()) { "朗读文本为空" }
        val payload = buildJsonObject {
            put("model", model)
            put("voice", voice.ifBlank { "alloy" })
            put("input", text.take(4000))
        }
        val request = Request.Builder()
            .url(endpoint(baseUrl, "/audio/speech"))
            .header("Authorization", "Bearer $apiKey")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(request).execute().use { response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            if (!response.isSuccessful) {
                throw IOException(
                    "语音合成 HTTP ${response.code}：${bytes.toString(Charsets.UTF_8).take(300)}"
                )
            }
            if (bytes.isEmpty()) throw IOException("语音合成返回为空")
            fixStreamedWavSizes(bytes)
        }
    }

    /** DeepSeek ASR：multipart `file`，响应 JSON `text`。 */
    suspend fun deepSeekTranscribe(
        baseUrl: String,
        apiKey: String,
        audio: ByteArray,
        fileName: String,
        mimeType: String,
    ): String = withContext(Dispatchers.IO) {
        require(audio.isNotEmpty()) { "音频为空" }
        require(audio.size <= 8 * 1024 * 1024) { "DeepSeek 音频超过 8MiB" }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                fileName,
                audio.toRequestBody(mimeType.ifBlank { "audio/wav" }.toMediaType()),
            )
            .build()
        val request = Request.Builder()
            .url(deepSeekEndpoint(baseUrl, "/tools/asr"))
            .header("Authorization", "Bearer $apiKey")
            .post(body)
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("DeepSeek 语音转写 HTTP ${response.code}：${text.take(300)}")
            }
            val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            root?.get("text")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: throw IOException("DeepSeek 语音转写返回为空")
        }
    }

    /** DeepSeek TTS：`voice_id` 仅 stella/tide；返回 audio/wav 字节流。 */
    suspend fun deepSeekSynthesize(
        baseUrl: String,
        apiKey: String,
        voice: String?,
        text: String,
    ): ByteArray = withContext(Dispatchers.IO) {
        require(text.isNotBlank()) { "朗读文本为空" }
        val voiceId = voice?.takeIf { it == "stella" || it == "tide" } ?: "stella"
        val payload = buildJsonObject {
            put("text", text.take(4000))
            put("voice_id", voiceId)
            put("format", "wav")
            put("filter_markdown", true)
        }
        val request = Request.Builder()
            .url(deepSeekEndpoint(baseUrl, "/tools/tts"))
            .header("Authorization", "Bearer $apiKey")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(request).execute().use { response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            if (!response.isSuccessful) {
                throw IOException(
                    "DeepSeek 语音合成 HTTP ${response.code}：${bytes.toString(Charsets.UTF_8).take(300)}"
                )
            }
            if (bytes.isEmpty()) throw IOException("DeepSeek 语音合成返回为空")
            fixStreamedWavSizes(bytes)
        }
    }

    /**
     * DeepSeek TTS 以流式返回 WAV，RIFF 与 data 长度字段是 0xFFFFFFFF；
     * MediaPlayer 会以 MEDIA_ERROR_UNKNOWN 拒绝。按实际字节数回填后再交给播放器。
     */
    internal fun fixStreamedWavSizes(bytes: ByteArray): ByteArray {
        if (bytes.size < 44) return bytes
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF") return bytes
        if (String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return bytes
        var pos = 12
        var dataStart = -1
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = readIntLE(bytes, pos + 4)
            if (id == "data") {
                dataStart = pos + 8
                writeIntLE(bytes, pos + 4, bytes.size - dataStart)
                break
            }
            if (size <= 0 || pos + 8 + size > bytes.size) break
            pos += 8 + size
        }
        if (dataStart > 0) writeIntLE(bytes, 4, bytes.size - 8)
        return bytes
    }

    private fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun writeIntLE(b: ByteArray, off: Int, value: Int) {
        b[off] = (value and 0xFF).toByte()
        b[off + 1] = ((value shr 8) and 0xFF).toByte()
        b[off + 2] = ((value shr 16) and 0xFF).toByte()
        b[off + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun endpoint(baseUrl: String, path: String): String {
        val base = baseUrl.trimEnd('/')
        return if (base.endsWith("/v1")) "$base$path" else "$base/v1$path"
    }

    private fun deepSeekEndpoint(baseUrl: String, path: String): String =
        DeepSeekSupport.root(baseUrl) + "/v1" + path
}