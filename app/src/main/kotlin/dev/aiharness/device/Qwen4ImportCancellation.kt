package dev.aiharness.device

import java.io.Closeable
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine

/** Runs on the caller's IO thread; it cannot finish before the blocking copy unwinds. */
internal suspend fun <T> withQwen4Import(
    runtimeError: () -> String?,
    cancelSignal: () -> Unit,
    copy: (Qwen4ImportCancellation) -> T,
): T {
    runtimeError()?.let { error(it) }
    return suspendCancellableCoroutine { continuation ->
        val reads = Qwen4ImportCancellation()
        continuation.invokeOnCancellation { reads.cancel(cancelSignal) }
        try {
            reads.checkActive()
            continuation.resume(copy(reads))
        } catch (e: Exception) {
            continuation.resumeWithException(e)
        }
    }
}

/** Owns at most one stream. A late open after cancellation closes itself before returning. */
internal class Qwen4ImportCancellation {
    private val active = AtomicReference<Closeable?>(null)

    fun checkActive() {
        if (active.get() === Cancelled) throw CancellationException("Qwen4 导入已取消")
    }

    fun <T : Closeable> own(handle: T, openStream: (T) -> InputStream): InputStream {
        val owned = OwnedRead(handle)
        if (!active.compareAndSet(null, owned)) {
            owned.close()
            checkActive()
            error("Qwen4 import already owns a stream")
        }
        try {
            checkActive()
            val stream = openStream(handle)
            // The auto-close stream assumes ownership of the same descriptor, never a second one.
            owned.target.compareAndSet(handle, stream)
            checkActive()
            return object : FilterInputStream(stream) {
                override fun close() = owned.close()
            }
        } catch (e: Throwable) {
            runCatching { owned.close() }.exceptionOrNull()?.let { if (it !== e) e.addSuppressed(it) }
            throw e
        }
    }

    fun cancel(cancelSignal: () -> Unit) {
        val previous = active.getAndSet(Cancelled)
        if (previous === Cancelled) return
        // Provider calls may block. Do neither on the cancelling thread, and don't let either block the other.
        cancellationIo.dispatch(EmptyCoroutineContext, Runnable { runCatching(cancelSignal) })
        if (previous != null) {
            cancellationIo.dispatch(EmptyCoroutineContext, Runnable { runCatching { previous.close() } })
        }
    }

    private inner class OwnedRead(handle: Closeable) : Closeable {
        val target = AtomicReference<Closeable?>(handle)

        override fun close() {
            val closing = target.getAndSet(null) ?: return
            try {
                closing.close()
            } finally {
                active.compareAndSet(this, null)
            }
        }
    }

    private object Cancelled : Closeable {
        override fun close() = Unit
    }

    private companion object {
        val cancellationIo = Dispatchers.IO.limitedParallelism(2)
    }
}
