package dev.aiharness.device

import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

internal class ScanAborted : IllegalStateException("SCAN_CANCELLED：扫描已取消；未生成文件")

/** One scan owns the UI from initial capture through publication. */
@Singleton
class DocScanBroker @Inject constructor() {
    internal enum class Action { NEXT, RETAKE, FINISH }
    internal data class Choice(val action: Action, val quad: ScanQuad, val enhance: ScanEnhance)
    internal class Request(
        val sessionId: String,
        val previewJpeg: ByteArray,
        val width: Int,
        val height: Int,
        val quad: ScanQuad,
        val fallback: Boolean,
        val enhance: ScanEnhance,
        val page: Int,
        val camera: Boolean,
        val canNext: Boolean,
        val canFinish: Boolean,
    ) {
        val id: String = UUID.randomUUID().toString()
        val answer = CompletableDeferred<Choice?>()
    }

    private val lock = Any()
    private var attached: String? = null
    private var visible = false
    private var active: Scan? = null
    private val current = MutableStateFlow<Request?>(null)
    internal val request = current.asStateFlow()
    internal val uiAttached: Boolean get() = synchronized(lock) { attached != null && visible }

    internal fun startUi(sessionId: String) = synchronized(lock) {
        if (attached != sessionId) active?.cancel()
        attached = sessionId
        visible = true
    }

    internal fun stopUi(sessionId: String) = synchronized(lock) {
        if (attached == sessionId) {
            visible = false
            // The system camera itself can stop our activity; a composition disposal still cancels.
            active?.takeUnless { it.inCamera }?.cancel()
        }
    }

    internal fun detachUi(sessionId: String) = synchronized(lock) {
        if (attached == sessionId) {
            attached = null
            visible = false
            active?.cancel()
        }
    }

    internal fun respond(id: String, choice: Choice?) = synchronized(lock) {
        current.value?.takeIf { it.id == id }?.let {
            if (choice == null) active?.cancel() else it.answer.complete(choice)
        }
    }

    internal inner class Scan(val sessionId: String) {
        val abort = CompletableDeferred<Unit>()
        var inCamera = false

        private var published = false

        fun checkActive() { if (abort.isCompleted) throw ScanAborted() }
        fun cancel() { if (!published) abort.complete(Unit) }

        // Serialize the final move with UI detachment. Once moved and recorded, the scan is complete.
        fun <T> publish(block: () -> T): T = synchronized(lock) {
            checkActive()
            if (attached != sessionId || !visible) throw ScanAborted()
            block().also { published = true }
        }

        suspend fun <T> capture(block: suspend () -> T): T {
            synchronized(lock) { checkActive(); inCamera = true }
            try { return block() } finally { synchronized(lock) { inCamera = false } }
        }

        suspend fun review(request: Request): Choice {
            synchronized(lock) { checkActive(); current.value = request }
            return try { withTimeoutOrNull(5 * 60_000L) { request.answer.await() } ?: throw ScanAborted() }
            finally { synchronized(lock) { if (current.value === request) current.value = null } }
        }
    }

    internal suspend fun <T> run(sessionId: String, block: suspend Scan.() -> T): T = coroutineScope {
        val scan = synchronized(lock) {
            check(sessionId.isNotBlank() && uiAttached && attached == sessionId) {
                "CHAT_UI_REQUIRED：请保持手机对话界面开启后重试"
            }
            check(active == null) { "SCAN_BUSY：请先完成或取消当前扫描" }
            Scan(sessionId).also { active = it }
        }
        val work = async { scan.block() }
        try {
            select {
                scan.abort.onAwait { throw ScanAborted() }
                work.onAwait { it }
            }
        } finally {
            work.cancel()
            // Keep the lease until the worker finishes recycling resources (including in-flight OCR).
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { work.join() }
            synchronized(lock) { if (active === scan) active = null }
        }
    }
}
