package dev.aiharness.device

import dev.aiharness.core.engine.RealtimeDictationHandshake
import kotlinx.coroutines.CancellationException
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** One bounded, identity-bound mailbox. Callbacks never drive the recorder or protocol. */
internal class LiveDictationSocket private constructor() {
    private val lock = Any()
    private val frames = ArrayDeque<String>()
    private var socket: WebSocket? = null
    private var early: WebSocket? = null
    private var attached = false
    private var upgraded = false
    enum class Failure { CONNECTION, SERVICE }

    private var terminal: Failure? = null
    private var retired = false

    val failure get() = synchronized(lock) { terminal }
    fun takeText(): String? = synchronized(lock) { if (retired) null else frames.removeFirstOrNull() }

    fun sendUpdate(frame: String): Boolean = send(frame, control = true)
    fun sendAudio(frame: String): Boolean = send(frame, control = false)

    private fun send(frame: String, control: Boolean): Boolean = synchronized(lock) {
        val live = socket ?: return false
        if (terminal != null || retired || !upgraded || (control && frames.isNotEmpty()) || live.queueSize() > 32_768) return false
        live.send(frame)
    }

    fun cancel() {
        val live = synchronized(lock) {
            retired = true
            frames.clear()
            early = null
            socket.also { socket = null }
        }
        try { live?.cancel() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }

    private inline fun accept(source: WebSocket, action: () -> Unit) = synchronized(lock) {
        if (retired || terminal != null) return
        if (attached) {
            if (socket !== source) return
        } else {
            if (early != null && early !== source) {
                terminal = Failure.CONNECTION
                frames.clear()
                return
            }
            early = source
        }
        action()
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = accept(webSocket) { upgraded = true }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = accept(webSocket) {
            terminal = if (response != null) Failure.SERVICE else Failure.CONNECTION
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = accept(webSocket) { terminal = Failure.CONNECTION }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = accept(webSocket) { terminal = Failure.CONNECTION }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = accept(webSocket) { terminal = Failure.SERVICE }
        override fun onMessage(webSocket: WebSocket, text: String) = accept(webSocket) {
            if (!upgraded || frames.size >= 32 || text.length > RealtimeDictationHandshake.MAX_TEXT_UNITS) terminal = Failure.SERVICE
            else frames.addLast(text)
        }
    }

    companion object {
        fun open(factory: WebSocket.Factory, request: Request): LiveDictationSocket? {
            val handle = LiveDictationSocket()
            val socket = try {
                factory.newWebSocket(request, handle.listener)
            } catch (e: CancellationException) {
                handle.cancel()
                throw e
            } catch (_: Exception) {
                handle.cancel()
                return null
            }
            synchronized(handle.lock) {
                if (handle.early != null && handle.early !== socket) {
                    handle.terminal = Failure.CONNECTION
                    handle.frames.clear()
                }
                handle.early = null
                handle.socket = socket
                handle.attached = true
            }
            return handle
        }
    }
}
