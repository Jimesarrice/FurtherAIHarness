package dev.aiharness.device

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaHttpClientTest {
    private val endpoint = "https://provider.example/v1/images/generations"
    private val request = buildJsonObject { put("model", "gpt-image-2.6-sunburst"); put("prompt", "fixture") }

    private class Reply(
        url: URL,
        private val http: Int,
        private val text: String,
        private val connectTimeout: Boolean = false,
        private val readTimeout: Boolean = false,
    ) : HttpURLConnection(url) {
        val body = ByteArrayOutputStream()
        override fun connect() { if (connectTimeout) throw SocketTimeoutException() }
        override fun getResponseCode(): Int {
            if (readTimeout) throw SocketTimeoutException()
            return http
        }
        override fun getOutputStream() = body
        override fun getInputStream() = ByteArrayInputStream(text.toByteArray())
        override fun getErrorStream() = ByteArrayInputStream(text.toByteArray())
        override fun getHeaderField(name: String) = if (name == "X-Request-ID") "gateway-trace-7" else null
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }

    private class Replay(private val opening: (URL) -> Reply) : MediaHttpClient() {
        lateinit var reply: Reply
        var connections = 0
        override fun connection(url: URL): HttpURLConnection = opening(url).also { reply = it; connections++ }
    }

    @Test fun distinguishesTimeoutBeforeWritingFromUnconfirmedSubmission() = runBlocking {
        val connectFail = Replay { Reply(it, 200, "", connectTimeout = true) }
        val early = assertFailsWith<MediaTransportException> { connectFail.json(endpoint, "secret", request) }
        assertEquals(MediaRequestPhase.CONNECT, early.phase)
        assertEquals(MediaTransportProblem.TIMEOUT, early.problem)
        assertTrue(early.beforeUpload)
        assertEquals(0, connectFail.reply.body.size())
        val responseFail = Replay { Reply(it, 200, "", readTimeout = true) }
        val late = assertFailsWith<MediaTransportException> { responseFail.json(endpoint, "secret", request) }
        assertEquals(MediaRequestPhase.RESPONSE_HEADERS, late.phase)
        assertFalse(late.beforeUpload)
        assertEquals(request.toString(), responseFail.reply.body.toString())
        assertEquals(1, responseFail.connections)
    }

    @Test fun preservesHttpStatusAndRequestIdAndNeverFollowsApiRedirect() = runBlocking {
        val fail = Replay { Reply(it, 502, """{"error":{"code":"upstream_error","message":"Upstream lost Bearer test-secret: https://provider.example/private"}}""") }
        val error = assertFailsWith<MediaHttpException> { fail.json(endpoint, "test-secret", request) }
        assertEquals(502, error.status)
        assertEquals("upstream_error", error.providerCode)
        assertEquals("gateway-trace-7", error.requestId)
        assertFalse(error.detail.orEmpty().contains("test-secret"))
        assertFalse(error.detail.orEmpty().contains("/private"))
        val redirect = Replay { Reply(it, 302, "<html>portal</html>") }
        assertEquals(302, assertFailsWith<MediaHttpException> { redirect.json(endpoint, "secret", request) }.status)
        assertEquals(1, redirect.connections)
        assertFalse(redirect.reply.instanceFollowRedirects)
    }

    @Test fun readsLargeImageJsonAndGivesNonJsonResponseAnExplicitReason() = runBlocking {
        val large = "A".repeat(5 * 1024 * 1024)
        val replay = Replay { Reply(it, 200, """{"data":[{"b64_json":"$large"}]}""") }
        val result = replay.json(endpoint, "test-secret", request)
        assertEquals(large.length, result.getValue("data").jsonArray.single().jsonObject.getValue("b64_json").jsonPrimitive.content.length)
        val html = Replay { Reply(it, 200, "<html>gateway</html>") }
        val failure = assertFailsWith<MediaTransportException> { html.json(endpoint, "test-secret", request) }
        assertEquals(MediaTransportProblem.NOT_JSON, failure.problem)
        assertEquals(200, failure.status)
        assertEquals("gateway-trace-7", failure.requestId)
    }
}
