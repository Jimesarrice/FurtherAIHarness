package dev.aiharness.device

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Qwen4ImportCancellationTest {
    @Test fun failedPreflightDoesNotEnterSafOrCopy() = runBlocking {
        var opens = 0
        var copies = 0
        val failure = runCatching {
            withQwen4Import({ "unsupported" }, { error("no signal expected") }) {
                opens++
                copies++
            }
        }.exceptionOrNull()
        assertEquals("unsupported", failure?.message)
        assertEquals(0, opens)
        assertEquals(0, copies)
    }

    @Test fun cancellationSignalsBlockedOpenAndClosesLateDescriptorOnce() = runBlocking {
        val opening = CountDownLatch(1)
        val signal = CountDownLatch(1)
        val returnHandle = CountDownLatch(1)
        val closes = AtomicInteger()
        val setup = AtomicInteger()
        val job = launch(Dispatchers.IO) {
            withQwen4Import({ null }, signal::countDown) { reads ->
                opening.countDown()
                returnHandle.awaitTest() // This fake provider ignores the signal until allowed to return.
                val descriptor = Closeable { closes.incrementAndGet() }
                reads.own(descriptor) {
                    setup.incrementAndGet()
                    ByteArrayInputStream(byteArrayOf())
                }.use { it.read() }
            }
        }
        try {
            opening.awaitTest()
            job.cancel()
            signal.awaitTest()
            assertFalse(job.isCompleted)
        } finally {
            returnHandle.countDown()
        }
        job.join()
        assertEquals(0, setup.get())
        assertEquals(1, closes.get())
    }

    @Test fun cancellationClosesDuringDescriptorToStreamTransferWithoutDoubleClose() = runBlocking {
        val wrapping = CountDownLatch(1)
        val returnStream = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val closes = AtomicInteger()
        val descriptor = Closeable { closes.incrementAndGet(); closed.countDown() }
        val job = launch(Dispatchers.IO) {
            withQwen4Import({ null }, {}) { reads ->
                reads.own(descriptor) {
                    wrapping.countDown()
                    returnStream.awaitTest()
                    object : ByteArrayInputStream(byteArrayOf()) {
                        override fun close() = descriptor.close()
                    }
                }.use { fail("cancelled stream must not be used") }
            }
        }
        try {
            wrapping.awaitTest()
            job.cancel()
            closed.awaitTest()
            assertFalse(job.isCompleted)
        } finally {
            returnStream.countDown()
        }
        job.join()
        assertEquals(1, closes.get())
    }

    @Test fun cancellationClosesBlockedReadEvenWhileSignalIsBlocked() = runBlocking {
        val reading = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val signalStarted = CountDownLatch(1)
        val finishSignal = CountDownLatch(1)
        val closes = AtomicInteger()
        val stream = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                closed.awaitTest()
                return -1
            }
            override fun close() { closes.incrementAndGet(); closed.countDown() }
        }
        val job = launch(Dispatchers.IO) {
            withQwen4Import({ null }, { signalStarted.countDown(); finishSignal.awaitTest() }) { reads ->
                reads.own(stream) { it }.use { it.read() }
            }
        }
        try {
            reading.awaitTest()
            job.cancel()
            signalStarted.awaitTest()
            closed.awaitTest()
            job.join()
            assertEquals(1, closes.get())
        } finally {
            finishSignal.countDown()
        }
    }

    private fun CountDownLatch.awaitTest() { assertTrue("timed out", await(5, SECONDS)) }
}
