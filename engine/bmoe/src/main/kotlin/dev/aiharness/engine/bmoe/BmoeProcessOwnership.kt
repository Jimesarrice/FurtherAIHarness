package dev.aiharness.engine.bmoe

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One READY incarnation; the Qwen4 credential is unique to this child. */
internal class BmoeReadySession(val key: String, val child: Process)

/** Tracks children of this manager instance, not arbitrary processes or the UI's server state. */
internal class BmoeProcessOwnership(private val submitDrainMs: Long = 2_000L) {
    private val lifecycle = Mutex()
    var current: Process? = null
        private set
    private val retired = mutableListOf<Process>()
    private var unknownLaunch = false

    // The monitor covers only state changes. The lifecycle mutex excludes new processes
    // during retirement, but waits at most submitDrainMs for a committed request write.
    private val submissionGate = Any()
    private var readySession: BmoeReadySession? = null
    private var pending: Submission? = null

    val ready: BmoeReadySession? get() = synchronized(submissionGate) { readySession }

    // Only under withLifecycle.
    fun publishReady(key: String, child: Process) = synchronized(submissionGate) {
        check(current === child && readySession == null && pending == null)
        BmoeReadySession(key, child).also { readySession = it }
    }

    // Called only after OkHttp has connected the socket; that exchange cannot migrate.
    fun trySubmit(session: BmoeReadySession, cancel: () -> Unit): Submission? = synchronized(submissionGate) {
        if (readySession !== session || !session.child.isAlive || pending != null) return@synchronized null
        Submission(cancel).also { pending = it }
    }

    inner class Submission(private val cancel: () -> Unit) : AutoCloseable {
        private val written = CompletableDeferred<Unit>()

        override fun close() {
            synchronized(submissionGate) { if (pending === this) pending = null }
            written.complete(Unit)
        }

        suspend fun drainOrCancel() {
            if (withTimeoutOrNull(submitDrainMs) { written.await(); true } != true) {
                try { cancel() } finally { close() }
            }
        }
    }

    suspend inline fun <T> withLifecycle(action: () -> T): T = lifecycle.withLock(action = action)

    // Only under withLifecycle. A forced destroy is not proof of exit; retain the handle.
    suspend fun stopChild(terminate: (Process) -> Unit) {
        retired.removeAll(::confirmedExited)
        val child = current ?: return
        val submission = synchronized(submissionGate) {
            readySession = null // Retirement wins against any later admission.
            pending
        }
        retired += child
        current = null
        withContext(NonCancellable) {
            try {
                try { submission?.drainOrCancel() } finally { terminate(child) }
            } finally {
                if (confirmedExited(child)) retired.removeAt(retired.lastIndex)
            }
        }
    }

    fun requireNoChild() {
        check(noChildCanOwnEndpoint()) { "无法确认先前的 BigMoeOnEdge 子进程已退出；未启动替代进程。" }
    }

    private fun noChildCanOwnEndpoint(): Boolean {
        if (current != null || unknownLaunch) return false
        retired.removeAll(::confirmedExited)
        return retired.isEmpty()
    }

    fun startChild(spawn: () -> Process): Process = startChild(prepare = {}, spawn = { spawn() })

    fun <T> startChild(prepare: () -> T, spawn: (T) -> Process): Process {
        requireNoChild()
        // NOT_STARTED: prepare does no process creation, regardless of exception type.
        val prepared = prepare()
        try {
            return spawn(prepared).also { current = it }
        } catch (t: Throwable) {
            // UNKNOWN: once spawn was called there is no handle to attest exit.
            unknownLaunch = true
            throw t
        }
    }

    fun tryReserveAbsence(): AutoCloseable? {
        val owner = Any()
        if (!lifecycle.tryLock(owner)) return null
        var handedOff = false
        try {
            if (!noChildCanOwnEndpoint()) return null
            val closed = AtomicBoolean()
            return AutoCloseable {
                if (closed.compareAndSet(false, true)) lifecycle.unlock(owner)
            }.also { handedOff = true }
        } finally {
            if (!handedOff) lifecycle.unlock(owner)
        }
    }

    private fun confirmedExited(child: Process): Boolean = try {
        child.exitValue() // Non-waiting; throws if the child has not exited.
        true
    } catch (_: Exception) {
        false
    }
}
