package dev.aiharness.engine.cloud

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private fun putIntLE(b: ByteArray, off: Int, value: Int) {
    b[off] = (value and 0xFF).toByte()
    b[off + 1] = ((value shr 8) and 0xFF).toByte()
    b[off + 2] = ((value shr 16) and 0xFF).toByte()
    b[off + 3] = ((value shr 24) and 0xFF).toByte()
}

private fun readIntLE(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xFF) or
        ((b[off + 1].toInt() and 0xFF) shl 8) or
        ((b[off + 2].toInt() and 0xFF) shl 16) or
        ((b[off + 3].toInt() and 0xFF) shl 24)

/** DeepSeek 全家桶语音端点：路径、鉴权、字段与响应解析（本地 MockWebServer）。 */
class OnlineAudioApiTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `deepseek tts posts voice id and returns audio`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/wav")
                .setBody("RIFFxxxxWAVE"),
        )
        val api = OnlineAudioApi()
        val bytes = api.deepSeekSynthesize(
            baseUrl = server.url("/").toString(),
            apiKey = "key",
            voice = "tide",
            text = "你好",
        )
        val request = server.takeRequest()
        assertEquals("/v1/tools/tts", request.path)
        assertEquals("Bearer key", request.getHeader("Authorization"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"voice_id\":\"tide\""))
        assertTrue(body.contains("\"format\":\"wav\""))
        assertEquals(12, bytes.size)
    }

    @Test
    fun `deepseek tts maps unknown voice to stella`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("RIFF"))
        val api = OnlineAudioApi()
        api.deepSeekSynthesize(server.url("/").toString(), "key", "alloy", "hi")
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("\"voice_id\":\"stella\""))
    }

    @Test
    fun `deepseek asr parses text and strips v1 base`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"request_id":"r1","text":"识别结果","duration_ms":1200}"""),
        )
        val api = OnlineAudioApi()
        val text = api.deepSeekTranscribe(
            baseUrl = server.url("/v1").toString(),
            apiKey = "k",
            audio = byteArrayOf(1, 2, 3),
            fileName = "a.wav",
            mimeType = "audio/wav",
        )
        val request = server.takeRequest()
        assertEquals("/v1/tools/asr", request.path)
        assertTrue(request.body.readUtf8().contains("filename=\"a.wav\""))
        assertEquals("识别结果", text)
    }

    @Test
    fun `streamed wav sizes are patched for media player`() = runBlocking {
        val payload = ByteArray(1000) { 7 }
        val header = ByteArray(44)
        "RIFF".toByteArray().copyInto(header, 0)
        putIntLE(header, 4, -1)
        "WAVE".toByteArray().copyInto(header, 8)
        "fmt ".toByteArray().copyInto(header, 12)
        putIntLE(header, 16, 16)
        putIntLE(header, 20, 1)
        putIntLE(header, 24, 24_000)
        "data".toByteArray().copyInto(header, 36)
        putIntLE(header, 40, -1)
        val wav = header + payload

        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(wav)))
        val out = OnlineAudioApi().deepSeekSynthesize(server.url("/").toString(), "k", "stella", "hi")
        assertEquals(wav.size - 8, readIntLE(out, 4))
        assertEquals(wav.size - 44, readIntLE(out, 40))
    }

    @Test
    fun `deepseek asr empty text is an error`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":""}"""))
        val api = OnlineAudioApi()
        val error = runCatching {
            api.deepSeekTranscribe(server.url("/").toString(), "k", byteArrayOf(1), "a.wav", "audio/wav")
        }.exceptionOrNull()
        assertTrue(error != null)
    }
}
