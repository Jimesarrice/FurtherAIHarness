package dev.aiharness.engine.bmoe

import java.io.IOException
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Test

class BmoeSubmissionBoundaryTest {
    @Test fun `preparation IOException does not poison later spawn but unknown spawn does`() = runBlocking {
        val owner = BmoeProcessOwnership()
        owner.withLifecycle {
            assertFailsWith<IOException> {
                owner.startChild(prepare = { throw IOException("log preflight") }, spawn = { fail("must not spawn") })
            }
            owner.requireNoChild()
            val child = FixtureBmoeProcess()
            assertSame(child, owner.startChild(prepare = { "prepared" }, spawn = { assertEquals("prepared", it); child }))
            owner.stopChild { child.exited = true }
            assertFailsWith<IOException> { owner.startChild { throw IOException("unknown launch") } }
            assertFailsWith<IllegalStateException> { owner.startChild { fail("cannot replace an uncertain child") } }
        }
        assertNull(owner.tryReserveAbsence())
    }

    @Test fun `retirement before admission drops the connected request without a POST`() = runBlocking {
        withTimeout(8_000) {
            Fixture().use { fx ->
                val atAdmission = CountDownLatch(1)
                val resume = CountDownLatch(1)
                val ready = fx.start()
                val client = fx.client(ready, beforeAdmission = { atAdmission.countDown(); resume.awaitSignal() })
                val call = async(Dispatchers.IO) { runCatching { fx.execute(client) } }
                try {
                    withContext(Dispatchers.IO) { atAdmission.awaitSignal() }
                    fx.retire(ready)
                    fx.start() // New generation before the old call attempts admission.
                } finally { resume.countDown() }
                assertIs<IOException>(call.await().exceptionOrNull())
                assertEquals(0, fx.posts.get())
            }
        }
    }

    @Test fun `admission before retirement drains exactly one old write but not its response`() = runBlocking {
        withTimeout(8_000) {
            Fixture().use { fx ->
                val admitted = CountDownLatch(1)
                val write = CountDownLatch(1)
                val ready = fx.start()
                val client = fx.client(ready, afterAdmission = { admitted.countDown(); write.awaitSignal() })
                val call = async(Dispatchers.IO) { fx.execute(client) }
                try {
                    withContext(Dispatchers.IO) { admitted.awaitSignal() }
                    val retired = async(start = CoroutineStart.UNDISPATCHED) { fx.retire(ready) }
                    assertNull(fx.owner.ready) // New submissions are blocked as the old one drains.
                    assertFalse(retired.isCompleted)
                    assertEquals(0, fx.posts.get())
                    write.countDown()
                    fx.received.await()
                    retired.await()
                    fx.start()
                    assertFalse(call.isCompleted) // Response intentionally still blocked.
                    assertEquals(1, fx.posts.get())
                    assertEquals("Bearer old", fx.credential.await())
                } finally {
                    write.countDown()
                    fx.respond.countDown()
                }
                assertEquals(204, call.await())
            }
        }
    }

    @Test fun `retirement cancels a stalled write and stale cleanup cannot block the next child`() = runBlocking {
        withTimeout(8_000) {
            Fixture(drainMs = 100).use { fx ->
                val admitted = CountDownLatch(1)
                val resume = CountDownLatch(1)
                val ready = fx.start()
                val client = fx.client(ready, afterAdmission = { admitted.countDown(); resume.awaitSignal() })
                val call = async(Dispatchers.IO) { runCatching { fx.execute(client) } }
                try {
                    withContext(Dispatchers.IO) { admitted.awaitSignal() }
                    fx.retire(ready)
                    val replacement = fx.start()
                    val next = assertNotNull(fx.owner.trySubmit(replacement) { fail("unexpected cancellation") })
                    next.use {
                        resume.countDown()
                        assertIs<IOException>(call.await().exceptionOrNull())
                        assertNull(fx.owner.trySubmit(replacement) { }) // Old cleanup cannot close the new lease.
                    }
                    assertEquals(0, fx.posts.get())
                } finally { resume.countDown() }
            }
        }
    }

    private class Fixture(drainMs: Long = 2_000L) : AutoCloseable {
        val owner = BmoeProcessOwnership(drainMs)
        val posts = AtomicInteger()
        val received = CompletableDeferred<Unit>()
        val credential = CompletableDeferred<String?>()
        val respond = CountDownLatch(1)
        private val server = LoopbackTestServer { exchange ->
            if (exchange.requestMethod == "POST") posts.incrementAndGet()
            credential.complete(exchange.requestHeaders.getFirst("Authorization"))
            received.complete(Unit)
            respond.awaitSignal()
            exchange.sendResponseHeaders(204, -1)
        }
        private val transport = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).readTimeout(5, SECONDS).build()
        private var first = true

        suspend fun start(): BmoeReadySession = owner.withLifecycle {
            owner.publishReady(if (first) "old" else "replacement", owner.startChild { FixtureBmoeProcess() })
                .also { first = false }
        }

        suspend fun retire(ready: BmoeReadySession) = owner.withLifecycle {
            owner.stopChild { child ->
                assertSame(ready.child, child)
                (child as FixtureBmoeProcess).exited = true
            }
        }

        fun client(ready: BmoeReadySession, beforeAdmission: () -> Unit = {}, afterAdmission: () -> Unit = {}) =
            singleBmoeExchange(transport) { call ->
                beforeAdmission()
                owner.trySubmit(ready, call::cancel)?.also { lease ->
                    try { afterAdmission() } catch (t: Throwable) { lease.close(); throw t }
                }
            }

        fun execute(client: OkHttpClient): Int = client.newCall(Request.Builder()
            .url("http://127.0.0.1:${server.port}/")
            .header("Authorization", "Bearer old")
            .post("probe".toRequestBody()).build()).execute().use { it.code }

        override fun close() {
            respond.countDown()
            server.close()
            transport.connectionPool.evictAll()
            transport.dispatcher.executorService.shutdownNow()
        }
    }
}

private fun CountDownLatch.awaitSignal() {
    if (!await(4, SECONDS)) throw IOException("fixture signal timed out")
}
