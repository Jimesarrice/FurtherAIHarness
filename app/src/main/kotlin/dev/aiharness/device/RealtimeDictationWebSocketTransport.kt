package dev.aiharness.device

import dev.aiharness.core.engine.RealtimeDictationHandshake
import dev.aiharness.core.engine.RealtimeDictationSocketFixture
import dev.aiharness.core.engine.RealtimeDictationSocketFixture.Kind
import java.net.Proxy
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.CancellationException
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** Unwired. Connection-only by default; HTTP Upgrade alone is never protocol readiness. */
internal class RealtimeDictationWebSocketTransport private constructor(
    private val factory: WebSocket.Factory,
    internal val supportsFixture: Boolean = false,
) {
    enum class Status { Upgraded, Ended }
    private enum class Mode { Connection, Handshake, Fixture }

    interface Handle {
        /** At most one upgrade and one terminal status; an unclaimed upgrade can be superseded. */
        fun poll(): Status?
        fun cancel()
    }

    interface HandshakeHandle : Handle {
        fun takeText(): String?
        fun enqueue(update: RealtimeDictationHandshake.Update): Boolean

        /** Arbitrate a parsed acknowledgement against terminal callbacks; owner then cancels. */
        fun claimReady(): Boolean
    }

    interface FixtureHandle : Handle {
        fun takeText(): String?
        fun enqueue(frame: RealtimeDictationSocketFixture.Outbound): Boolean
        fun claimCompleted(): Boolean
    }

    fun start(recipient: RealtimeDictationRecipient, bearer: String): Handle? = open(recipient, bearer, Mode.Connection)

    fun startHandshake(recipient: RealtimeDictationRecipient, bearer: String): HandshakeHandle? =
        open(recipient, bearer, Mode.Handshake)

    fun startFixture(recipient: RealtimeDictationRecipient, bearer: String): FixtureHandle? =
        if (supportsFixture) open(recipient, bearer, Mode.Fixture) else null

    fun startLive(recipient: RealtimeDictationRecipient, bearer: String): LiveDictationSocket? {
        val request = request(recipient, bearer) ?: return null
        return LiveDictationSocket.open(factory, request)
    }

    private fun open(recipient: RealtimeDictationRecipient, bearer: String, mode: Mode): Exchange? {
        val request = request(recipient, bearer) ?: return null
        val exchange = Exchange(mode)
        val socket = try {
            factory.newWebSocket(request, exchange.listener)
        } catch (cancelled: CancellationException) {
            exchange.cancel()
            throw cancelled
        } catch (_: Exception) {
            // Until a factory returns a handle it owns cleanup. A callback alone is not ownership.
            exchange.cancel()
            return null
        }
        exchange.attach(socket)
        return exchange
    }

    private class Exchange(private val mode: Mode) : HandshakeHandle, FixtureHandle {
        private val stagesText = mode != Mode.Connection
        private enum class State { Waiting, UpgradePending, UpgradeClaimed, EndPending, Retired }
        private enum class Signal { Open, End, Text }

        private val lock = Any()
        private var attached = false
        private var live: WebSocket? = null
        private var earlySource: WebSocket? = null
        private var ambiguous = false
        private var state = State.Waiting
        private var pendingText: String? = null
        private var selected: Kind? = null
        private var enqueued: Kind? = null

        // The one-slot limit applies only to application retention. OkHttp can assemble or
        // decompress a message before calling the listener; this does not bound that memory.
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = signal(webSocket, Signal.Open)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = signal(webSocket, Signal.End)
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = signal(webSocket, Signal.End)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = signal(webSocket, Signal.End)
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (stagesText) signal(webSocket, Signal.Text, text)
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (stagesText) signal(webSocket, Signal.End)
            }
        }

        fun attach(socket: WebSocket) {
            val abort = synchronized(lock) {
                attached = true
                if (ambiguous || (earlySource != null && earlySource !== socket)) markEnded()
                earlySource = null
                if (state == State.Retired || (!stagesText && state == State.EndPending)) socket else {
                    live = socket
                    null
                }
            }
            abort?.let(::cancelSocket)
        }

        private fun signal(source: WebSocket, signal: Signal, text: String? = null) {
            val abort = synchronized(lock) {
                if (state == State.Retired) return
                if (attached) {
                    if (live !== source) return
                } else {
                    // Retain at most one early identity; ambiguity fails closed at attachment.
                    val earlier = earlySource
                    if (earlier == null) earlySource = source
                    else if (earlier !== source) {
                        ambiguous = true
                        if (stagesText) markEnded()
                    }
                }
                when (signal) {
                    Signal.End -> {
                        markEnded()
                        // For a handshake the owner detaches before invoking external cancel.
                        // Keep the handle for cleanup only; EndPending cannot take or send text.
                        if (stagesText) null else live.also { live = null }
                    }
                    Signal.Open -> {
                        if (state == State.Waiting) state = State.UpgradePending
                        null
                    }
                    Signal.Text -> {
                        if (state == State.EndPending) return
                        if (state == State.Waiting || pendingText != null ||
                            checkNotNull(text).length > RealtimeDictationHandshake.MAX_TEXT_UNITS
                        ) markEnded() else pendingText = text
                        null
                    }
                }
            }
            abort?.let(::cancelSocket)
        }

        private fun markEnded() {
            state = State.EndPending
            pendingText = null
        }

        override fun takeText(): String? = synchronized(lock) {
            if (!stagesText || state != State.UpgradeClaimed || selected != enqueued) return null
            pendingText.also { pendingText = null }
        }

        override fun enqueue(update: RealtimeDictationHandshake.Update): Boolean =
            mode == Mode.Handshake && enqueueFrame(Kind.Update, update.encode())

        override fun enqueue(frame: RealtimeDictationSocketFixture.Outbound): Boolean =
            mode == Mode.Fixture && enqueueFrame(frame.kind, frame.encode())

        private fun enqueueFrame(kind: Kind, frame: String): Boolean {
            val predecessor = when (kind) {
                Kind.Update -> null
                Kind.Append -> Kind.Update
                Kind.Finish -> Kind.Append
            }
            val socket = synchronized(lock) {
                if (state != State.UpgradeClaimed || selected != predecessor || enqueued != predecessor) return false
                // Nothing already staged can be a reply to the next outbound frame.
                if (pendingText != null) {
                    markEnded()
                    return false
                }
                checkNotNull(live).also { selected = kind }
            }
            // A later terminal callback cannot retract a selected send. Inline replies are
            // retained only if the send returns true (local acceptance, not remote receipt).
            var accepted = false
            try {
                accepted = socket.send(frame)
                return accepted
            } finally {
                synchronized(lock) {
                    if (state == State.UpgradeClaimed) {
                        if (accepted) enqueued = kind else markEnded()
                    }
                }
            }
        }

        override fun claimReady(): Boolean = mode == Mode.Handshake && claim(Kind.Update)

        override fun claimCompleted(): Boolean = mode == Mode.Fixture && claim(Kind.Finish)

        private fun claim(last: Kind): Boolean = synchronized(lock) {
            if (state != State.UpgradeClaimed || enqueued != last) return false
            // A staged extra fixture frame means the script has not ended cleanly.
            if (mode == Mode.Fixture && pendingText != null) return false
            state = State.Retired
            pendingText = null
            true
        }

        override fun poll(): Status? = synchronized(lock) {
            when (state) {
                State.UpgradePending -> Status.Upgraded.also { state = State.UpgradeClaimed }
                State.EndPending -> Status.Ended.also { state = State.Retired }
                else -> null
            }
        }

        override fun cancel() {
            val socket = synchronized(lock) {
                state = State.Retired
                earlySource = null
                pendingText = null
                live.also { live = null }
            }
            socket?.let(::cancelSocket)
        }

        private fun cancelSocket(socket: WebSocket) {
            try {
                socket.cancel()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Already detached. No retry or exposure of transport details.
            }
        }
    }

    companion object {
        private val BEARER = Regex("[A-Za-z0-9._~+/-]+=*")

        fun create() = RealtimeDictationWebSocketTransport(dedicatedClient())
        fun createLive() = RealtimeDictationWebSocketTransport(
            dedicatedClient().newBuilder().pingInterval(10, SECONDS).build(),
        )
        internal fun forTesting(factory: WebSocket.Factory, supportsFixture: Boolean = true) =
            RealtimeDictationWebSocketTransport(factory, supportsFixture)

        internal fun dedicatedClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(10, SECONDS)
            .readTimeout(10, SECONDS)
            .writeTimeout(10, SECONDS)
            .build()

        private fun request(recipient: RealtimeDictationRecipient, bearer: String): Request? {
            if (bearer.length !in 1..512 || !BEARER.matches(bearer)) return null
            val endpoint = recipient.endpoint
            if (endpoint.scheme != "wss" || endpoint.port != -1 || endpoint.rawUserInfo != null ||
                endpoint.rawFragment != null || endpoint.rawQuery != "model=${recipient.model}"
            ) return null
            val expected = "https://${endpoint.rawAuthority}${endpoint.rawPath}?${endpoint.rawQuery}"
            val url = expected.toHttpUrlOrNull() ?: return null
            if (url.toString() != expected || url.scheme != "https" || url.host != endpoint.host || url.port != 443 ||
                url.encodedPath != endpoint.rawPath || url.querySize != 1 || url.queryParameter("model") != recipient.model ||
                url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null
            ) return null
            return Request.Builder().url(url).header("Authorization", "Bearer $bearer").get().build()
        }
    }
}
