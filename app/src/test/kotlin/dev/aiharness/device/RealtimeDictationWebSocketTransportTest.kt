package dev.aiharness.device

import dev.aiharness.device.RealtimeDictationWebSocketTransport.Status.Ended
import dev.aiharness.device.RealtimeDictationWebSocketTransport.Status.Upgraded
import java.net.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Test

class RealtimeDictationWebSocketTransportTest {
    @Test
    fun fixedRequestIsExactAndSubmittedOnce() {
        val factory = Factory()
        val handle = factory.start()
        val request = factory.socket.request()
        assertEquals(1, factory.calls)
        assertEquals("https://fixture-workspace.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=qwen3-asr-flash-realtime", request.url.toString())
        assertEquals(443, request.url.port)
        assertEquals("GET", request.method)
        assertNull(request.body)
        assertEquals(setOf("Authorization"), request.headers.names())
        assertEquals(listOf("Bearer $bearer"), request.headers.values("Authorization"))
        assertNull(handle.poll())
        handle.cancel()
        assertEquals(1, factory.socket.cancels)
    }

    @Test
    fun clientIsDedicatedAndDoesNotRelaxTlsOrUseRedirects() {
        val client = RealtimeDictationWebSocketTransport.dedicatedClient()
        val default = OkHttpClient()
        assertSame(default.hostnameVerifier, client.hostnameVerifier)
        assertEquals(default.certificatePinner, client.certificatePinner)
        assertEquals(default.connectionSpecs, client.connectionSpecs)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertSame(Authenticator.NONE, client.authenticator)
        assertSame(Authenticator.NONE, client.proxyAuthenticator)
        assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        assertSame(Proxy.NO_PROXY, client.proxy)
        assertEquals(listOf(Protocol.HTTP_1_1), client.protocols)
        assertTrue(client.interceptors.isEmpty() && client.networkInterceptors.isEmpty())
        assertEquals(listOf(10_000, 10_000, 10_000), listOf(client.connectTimeoutMillis, client.readTimeoutMillis, client.writeTimeoutMillis))
    }

    @Test
    fun invalidBearerNeverReachesFactory() {
        val factory = Factory()
        val transport = RealtimeDictationWebSocketTransport.forTesting(factory)
        for (invalid in listOf("", "a".repeat(513), " spaced", "line\nbreak", "a\u0000b", "é", "x=y", "=")) {
            assertNull(transport.start(recipient, invalid))
        }
        assertEquals(0, factory.calls)
    }

    @Test
    fun inlineAndDelayedUpgradeEachPollOnce() {
        for (inline in listOf(false, true)) {
            val factory = Factory { if (inline) it.open(); it.socket }
            val handle = factory.start()
            if (!inline) {
                assertNull(handle.poll())
                factory.open()
            }
            factory.open()
            assertEquals(Upgraded, handle.poll())
            factory.open()
            assertNull(handle.poll())
            handle.cancel()
            assertEquals(1, factory.socket.cancels)
        }
    }

    @Test
    fun terminalBeforeClaimSupersedesUpgrade() {
        for (inline in listOf(false, true)) {
            val factory = Factory { if (inline) { it.open(); it.fail() }; it.socket }
            val handle = factory.start()
            if (!inline) { factory.open(); factory.fail() }
            assertEquals(Ended, handle.poll())
            factory.open()
            factory.fail()
            handle.cancel()
            assertNull(handle.poll())
            assertEquals(1, factory.socket.cancels)
        }
    }

    @Test
    fun terminalAfterClaimIsDistinctAndPeerClosingCancelsOnce() {
        val factory = Factory()
        val handle = factory.start()
        factory.open()
        assertEquals(Upgraded, handle.poll())
        factory.listener.onClosing(factory.socket, 1000, "fixture reason")
        factory.listener.onClosed(factory.socket, 1000, "fixture reason")
        assertEquals(Ended, handle.poll())
        assertNull(handle.poll())
        assertEquals(1, factory.socket.cancels)
    }

    @Test
    fun foreignCallbacksAfterAttachCannotPublishOrCancel() {
        val factory = Factory()
        val handle = factory.start()
        val foreign = Socket(factory.socket.request())
        factory.open(foreign)
        factory.fail(foreign)
        assertNull(handle.poll())
        assertEquals(0, foreign.cancels)
        assertEquals(0, factory.socket.cancels)
        factory.open()
        assertEquals(Upgraded, handle.poll())
        handle.cancel()
    }

    @Test
    fun foreignOrAmbiguousEarlyCallbacksFailClosedForReturnedSocketOnly() {
        for (ambiguous in listOf(false, true)) {
            lateinit var foreign: Socket
            val factory = Factory {
                foreign = Socket(it.socket.request())
                it.open(foreign)
                if (ambiguous) it.open()
                it.socket
            }
            val handle = factory.start()
            assertEquals(Ended, handle.poll())
            assertNull(handle.poll())
            assertEquals(0, foreign.cancels)
            assertEquals(1, factory.socket.cancels)
        }
    }

    @Test
    fun cancelDropsPendingUpgradeAndLateCallbacks() {
        val factory = Factory()
        val handle = factory.start()
        factory.open()
        handle.cancel()
        handle.cancel()
        factory.open()
        factory.fail()
        assertNull(handle.poll())
        assertEquals(1, factory.socket.cancels)
    }

    @Test
    fun cancelRunsOutsideStateLockAndDetachesBeforeCallback() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val factory = Factory()
            val handle = factory.start()
            factory.open()
            var callbackFinished = false
            factory.socket.onCancel = {
                worker.submit { factory.fail(); assertNull(handle.poll()) }.get(5, SECONDS)
                callbackFinished = true
            }
            handle.cancel()
            assertTrue(callbackFinished)
            assertEquals(1, factory.socket.cancels)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun cancelExceptionsDoNotReopenOrRetry() {
        val cancelled = CancellationException("fixture cancellation")
        for (failure in listOf(IllegalStateException("fixture failure"), cancelled)) {
            val factory = Factory()
            val handle = factory.start()
            factory.open()
            factory.socket.onCancel = { throw failure }
            if (failure === cancelled) assertSame(cancelled, assertFailsWith<CancellationException> { handle.cancel() })
            else handle.cancel()
            handle.cancel()
            factory.open()
            assertNull(handle.poll())
            assertEquals(1, factory.socket.cancels)
        }
    }

    @Test
    fun factoryThrowDoesNotClaimEarlySocketAndPreservesCancellation() {
        val cancelled = CancellationException("fixture cancellation")
        for (failure in listOf(IllegalStateException("fixture failure"), cancelled)) {
            val factory = Factory { it.open(); throw failure }
            val transport = RealtimeDictationWebSocketTransport.forTesting(factory)
            if (failure === cancelled) {
                assertSame(cancelled, assertFailsWith<CancellationException> { transport.start(recipient, bearer) })
            } else assertNull(transport.start(recipient, bearer))
            factory.fail()
            assertEquals(1, factory.calls)
            assertEquals(0, factory.socket.cancels)
        }
    }

    @Test
    fun framesDoNotPublishStatesAndHandleDoesNotExposeRequestOrCredential() {
        val factory = Factory()
        val handle = factory.start()
        factory.listener.onMessage(factory.socket, "fixture text")
        factory.listener.onMessage(factory.socket, ByteString.EMPTY)
        assertNull(handle.poll())
        assertFalse(handle.toString().contains(bearer))
        assertFalse(handle.toString().contains("fixture-workspace"))
        handle.cancel()
    }

    private class Factory(private val duringStart: (Factory) -> Socket = { it.socket }) : WebSocket.Factory {
        lateinit var listener: WebSocketListener
        lateinit var socket: Socket
        var calls = 0

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            calls++
            this.listener = listener
            socket = Socket(request)
            return duringStart(this)
        }

        fun start() = assertNotNull(RealtimeDictationWebSocketTransport.forTesting(this).start(recipient, bearer))
        fun open(source: Socket = socket) = listener.onOpen(source, Response.Builder()
            .request(source.request()).protocol(Protocol.HTTP_1_1).code(101).message("fixture upgrade").build())
        fun fail(source: Socket = socket) = listener.onFailure(source, IllegalStateException("fixture details"), null)
    }

    private class Socket(private val original: Request) : WebSocket {
        var cancels = 0
        var onCancel: () -> Unit = {}
        override fun request() = original
        override fun queueSize() = 0L
        override fun send(text: String): Boolean = throw AssertionError("must not send")
        override fun send(bytes: ByteString): Boolean = throw AssertionError("must not send")
        override fun close(code: Int, reason: String?): Boolean = throw AssertionError("must not queue close")
        override fun cancel() { cancels++; onCancel() }
    }

    private companion object {
        val recipient = checkNotNull(RealtimeDictationRecipient.fromWorkspaceLabel("fixture-workspace"))
        const val bearer = "fixture-token_01="
    }
}
