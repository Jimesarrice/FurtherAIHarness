package dev.aiharness.device.image

import dev.aiharness.engine.image.*
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class QwenDitMemoryWaitTest {
    @get:Rule val temp = TemporaryFolder()

    private class Clock {
        var ms = 0L
        val sleeps = mutableListOf<Long>()
        val reads = mutableListOf<Long>()
        fun waiter(hint: Long? = 100, cancel: () -> Boolean = { false }, sample: (Long) -> Long?) =
            QwenDitMemoryWait(hint, cancel, { ms }, { reads += ms; sample(ms) }, { sleeps += it; ms += it })
    }

    @Test fun firstSampleAboveOrEqualReturnsWithoutSleeping() {
        for (available in listOf(101L, 100L)) {
            val t = Clock()
            t.waiter { available }.onProgress(5)
            assertEquals(listOf(0L), t.reads)
            assertTrue(t.sleeps.isEmpty())
        }
    }

    @Test fun belowThenRecoveryReturnsOnFirstSufficientPoll() {
        val t = Clock()
        t.waiter { if (it < 2_000) 99 else 100 }.onProgress(5)
        assertEquals(listOf(0L, 1_000L, 2_000L), t.reads)
        assertEquals(2_000L, t.ms)
    }

    @Test fun realPicoRecoveryTraceReleasesAtFirstPollAfterObservedCrossing() {
        // GF3 device trace progress5-0265cc65-complete-stage.log through the first crossing.
        val sampleMs = listOf(0L, 1013, 2027, 3031, 4036, 5041, 6045, 7051, 8054, 9058,
            10065, 11069, 12071, 13076, 14080, 15086, 16090, 17094, 18097)
        val sampleKb = listOf(4973212L, 4988100, 4991480, 4990644, 4989252, 4986520, 4960164, 4957904,
            4953784, 4948464, 4946876, 4945180, 4941332, 4939028, 4938208, 4936664, 4936192, 4935824, 9175784)
        val observedGateKb = 5535L * 1024
        val hint = qwenDitWaitHintKb(ImageDimensions(128, 128))
        assertEquals(18_097L, sampleMs[sampleKb.indexOfFirst { it >= observedGateKb }])
        assertEquals(18_097L, sampleMs[sampleKb.indexOfFirst { it >= hint }])
        // Hold each measured value until the next sample. The actual crossing may be earlier.
        val t = Clock()
        t.waiter(hint) { now -> sampleKb[sampleMs.indexOfLast { it <= now }] }.onProgress(5)
        assertEquals(19_000L, t.ms)
        assertEquals((0L..19_000L step 1_000L).toList(), t.reads)
    }

    @Test fun realEditRecoveryTraceReleasesAtFirstPollAfterObservedCrossing() {
        // Same live edit, QA job c6e7f3c3: phase=progress5_sample through the first crossing.
        val samples = listOf(0L to 4_798_472L, 1_001L to 4_821_908L, 2_001L to 4_822_000L, 3_001L to 9_203_076L)
        val hint = assertNotNull(qwenEditDitWaitHintKb(editRequest(), listOf(ImageDimensions(512, 512))))
        assertEquals(3_001L, samples.first { it.second >= 5_815L * 1024 }.first)
        assertEquals(3_001L, samples.first { it.second >= hint }.first)
        val t = Clock()
        t.waiter(hint) { now -> samples.last { it.first <= now }.second }.onProgress(5)
        assertEquals(listOf(0L, 1_000L, 2_000L, 3_000L, 4_000L), t.reads)
        assertEquals(4_000L, t.ms)
    }

    @Test fun timeoutStopsWithoutReadingAtDeadline() {
        val t = Clock()
        t.waiter { 99 }.onProgress(5)
        assertEquals(35_000L, t.ms)
        assertEquals((0L..34_000L step 1_000L).toList(), t.reads)
        assertTrue(t.sleeps.all { it in 1..100 })
    }

    @Test fun plateauBetweenObservedGateAndHintReturnsAtDeadline() {
        val t = Clock()
        // Above the gate in one measured PICO request, but below the advisory hint.
        t.waiter(qwenDitWaitHintKb(ImageDimensions(128, 128))) { 5540L * 1024 }.onProgress(5)
        assertEquals(35_000L, t.ms)
        assertEquals(35, t.reads.size)
    }

    @Test fun lateSamplingDoesNotAddSleepAfterDeadline() {
        val t = Clock()
        t.waiter { t.ms += 35_000; 99 }.onProgress(5)
        assertEquals(listOf(0L), t.reads)
        assertTrue(t.sleeps.isEmpty())
    }

    @Test fun cancellationBeforeOrBetweenPollsReturnsPromptly() {
        val t = Clock()
        t.waiter(cancel = { true }) { 99 }.onProgress(5)
        assertTrue(t.reads.isEmpty())
        t.waiter(cancel = { t.ms >= 225 }) { 99 }.onProgress(5)
        assertEquals(300L, t.ms)
        assertEquals(listOf(0L), t.reads)
    }

    @Test fun unreadableInvalidOrThrowingSamplesReturnNormally() {
        val providers = listOf<(Long) -> Long?>({ null }, { -1 }, { throw IOException("test") }, { throw SecurityException("test") })
        for (provider in providers) {
            val t = Clock()
            val wait = t.waiter(sample = provider)
            wait.onProgress(5)
            wait.onProgress(5)
            assertEquals(listOf(0L), t.reads)
            assertTrue(t.sleeps.isEmpty())
        }
        val t = Clock()
        t.waiter { if (it == 0L) 99 else null }.onProgress(5)
        assertEquals(1_000L, t.ms)
    }

    @Test fun interruptedPauseReturnsNormallyAndRestoresInterruptFlag() {
        var pauses = 0
        val wait = QwenDitMemoryWait(100, { false }, { 0 }, { 99 }, {
            pauses++
            throw InterruptedException("test")
        })
        try {
            wait.onProgress(5)
            assertEquals(1, pauses)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun missingEditHintNeverSamplesAndOnlyFirstExactFiveSamplesWithAHint() {
        val t = Clock()
        val edit = t.waiter(hint = qwenEditDitWaitHintKb(editRequest(), emptyList())) { 100 }
        (0..100).forEach(edit::onProgress)
        assertTrue(t.reads.isEmpty())
        val text = t.waiter { 100 }
        listOf(0, 4, 6, 10).forEach(text::onProgress)
        assertTrue(t.reads.isEmpty())
        listOf(5, 5, 6, 5).forEach(text::onProgress)
        assertEquals(listOf(0L), t.reads)
    }

    @Test fun parsesKernelMemAvailableOnly() {
        assertEquals(5_671_936L, parseMemAvailableKb("MemAvailable:    5671936 kB"))
        for (bad in listOf("MemFree: 5671936 kB", "MemAvailable: -1 kB", "MemAvailable: ??? kB",
                "MemAvailable: 12", "MemAvailable: 999999999999999999999999 kB")) {
            assertNull(parseMemAvailableKb(bad), bad)
        }
    }

    @Test fun allTextRatiosUseVendorGeometryAndPicoUsesNativeMinimum() {
        // Square, 4:3, 3:2, 16:9. Width/height swapped on the portrait cases.
        val expected = mapOf(
            ImageTier.STANDARD to listOf(Triple(512, 512, 5928), Triple(576, 448, 5920), Triple(640, 416, 5936), Triple(672, 384, 5920)),
            ImageTier.FAST to listOf(Triple(384, 384, 5704), Triple(448, 320, 5696), Triple(480, 320, 5716), Triple(512, 288, 5704)),
            ImageTier.TINY to listOf(Triple(320, 320, 5616), Triple(384, 288, 5632), Triple(384, 256, 5608), Triple(416, 256, 5624)),
            ImageTier.PICO to listOf(Triple(128, 128, 5544), Triple(144, 112, 5544), Triple(160, 112, 5544), Triple(176, 96, 5544)),
        )
        for ((tier, rows) in expected) {
            val pairs = listOf(rows[0], rows[1], rows[1].flip(), rows[2], rows[2].flip(), rows[3], rows[3].flip())
            for ((ratio, row) in ImageRatio.entries.filter { it != ImageRatio.REFERENCE }.zip(pairs)) {
                val (w, h, mib) = row
                val size = qwenTextImageSize(ImageRequest("test", ratio, tier, 6, 0, true))
                assertEquals(ImageDimensions(w, h), size, "$tier $ratio")
                assertEquals(mib * 1024L, qwenDitWaitHintKb(size), "$tier $ratio")
            }
        }
    }

    @Test fun nativeFloorAndMinimumApplyIndependentlyToAxes() {
        for (width in listOf(128, 255, 256, 271, 287)) {
            assertEquals(5544L * 1024, qwenDitWaitHintKb(ImageDimensions(width, 255)))
        }
        assertEquals(5560L * 1024, qwenDitWaitHintKb(ImageDimensions(288, 255)))
        assertEquals(5560L * 1024, qwenDitWaitHintKb(ImageDimensions(255, 319)))
        assertEquals(5576L * 1024, qwenDitWaitHintKb(ImageDimensions(255, 320)))
    }

    @Test fun squareEditUsesVendorTargetAreaForAllThreeTiers() {
        val square = listOf(ImageDimensions(512, 512))
        for ((tier, expectedMiB) in listOf(ImageTier.TINY to 5816, ImageTier.FAST to 5992, ImageTier.STANDARD to 6440)) {
            assertEquals(expectedMiB * 1024L, qwenEditDitWaitHintKb(editRequest(tier), square), tier.name)
        }
    }

    @Test fun editGeometryRoundsNearestWithTiesUpAndClampsEachAxis() {
        val request = editRequest()
        // Widths directly below/at/above 336 px; native height rounds to 320 px in all three cases.
        assertEquals(5816L * 1024, qwenEditDitWaitHintKb(request, listOf(ImageDimensions(440, 400))))
        assertEquals(5856L * 1024, qwenEditDitWaitHintKb(request, listOf(ImageDimensions(441, 400))))
        assertEquals(5856L * 1024, qwenEditDitWaitHintKb(request, listOf(ImageDimensions(442, 400))))
        // 4:1 gives 640x160 before clamping the short axis to 256; likewise for its transpose.
        assertEquals(6056L * 1024, qwenEditDitWaitHintKb(request, listOf(ImageDimensions(512, 128))))
        assertEquals(6056L * 1024, qwenEditDitWaitHintKb(request, listOf(ImageDimensions(128, 512))))
    }

    @Test fun editIncludesBothReferencesAndLastSetsOutputRatio() {
        val request = editRequest(count = 2)
        val square = ImageDimensions(512, 512)
        val wide = ImageDimensions(512, 128)
        assertEquals(6136L * 1024, qwenEditDitWaitHintKb(request, listOf(wide, square)))
        assertEquals(6256L * 1024, qwenEditDitWaitHintKb(request, listOf(square, wide)))
    }

    @Test fun unreliableEditGeometryLeavesAdmissionToNative() {
        val request = editRequest()
        val square = ImageDimensions(512, 512)
        assertNull(qwenEditDitWaitHintKb(request, emptyList()))
        assertNull(qwenEditDitWaitHintKb(request, listOf(square, square)))
        assertNull(qwenEditDitWaitHintKb(editRequest(count = 2), listOf(square)))
        assertNull(qwenEditDitWaitHintKb(ImageRequest("test", ImageRatio.SQUARE, ImageTier.TINY, 6, 0, true), listOf(square)))
        for (bad in listOf(ImageDimensions(0, 512), ImageDimensions(512, -1), ImageDimensions(8193, 1), ImageDimensions(4000, 4001))) {
            assertNull(qwenEditDitWaitHintKb(request, listOf(bad)), bad.toString())
        }
    }

    @Test fun editWithSufficientFirstSampleDoesNotSleepOrResample() {
        val hint = assertNotNull(qwenEditDitWaitHintKb(editRequest(), listOf(ImageDimensions(512, 512))))
        for (available in listOf(hint, hint + 1)) {
            val t = Clock()
            val wait = t.waiter(hint) { available }
            listOf(0, 3, 4, 6, 5, 5, 10).forEach(wait::onProgress)
            assertEquals(listOf(0L), t.reads)
            assertTrue(t.sleeps.isEmpty())
        }
    }

    @Test fun editPlateauAboveMeasuredNativeGateStillReturnsAtDeadline() {
        val t = Clock()
        val hint = qwenEditDitWaitHintKb(editRequest(), listOf(ImageDimensions(512, 512)))
        t.waiter(assertNotNull(hint)) { 5815L * 1024 }.onProgress(5)
        assertEquals(35_000L, t.ms)
        assertEquals((0L..34_000L step 1_000L).toList(), t.reads)
    }

    @Test fun jobCancelReleasesWaitButPreservesNativeDrainAndDiscard() = assertDrain(cancelService = false)

    @Test fun serviceCoroutineCancellationReleasesWaitAndMarksInterrupted() = assertDrain(cancelService = true)

    @Test fun editJobCancelStillDiscardsOutputAfterNativeDrains() = assertDrain(cancelService = false, edit = true)

    @Test fun editServiceCancellationStillMarksInterruptedAfterNativeDrains() = assertDrain(cancelService = true, edit = true)

    @Test fun nativeEditRefusalAfterServiceCancellationRetainsNativeErrorMapping() =
        assertDrain(cancelService = true, edit = true, nativeRefusal = true)

    @Test fun explicitEditCancellationTakesPriorityOverNativeRefusal() =
        assertDrain(cancelService = false, edit = true, nativeRefusal = true)

    private fun editRequest(tier: ImageTier = ImageTier.TINY, count: Int = 1) =
        ImageRequest("test", ImageRatio.REFERENCE, tier, 6, 0, true, List(count) { "synthetic-$it.png" })

    private fun assertDrain(cancelService: Boolean, edit: Boolean = false, nativeRefusal: Boolean = false) = runBlocking {
        val dir = temp.newFolder()
        val inWait = CountDownLatch(1)
        val allowPoll = CountDownLatch(1)
        val nativeDraining = CountDownLatch(1)
        val allowNativeReturn = CountDownLatch(1)
        lateinit var jobs: LocalImageJobs
        jobs = LocalImageJobs(dir, LocalImageBackend { request, output, progress ->
            val coroutineJob = currentCoroutineContext()[Job]
            val clock = Clock()
            val hint = if (edit) assertNotNull(qwenEditDitWaitHintKb(request, listOf(ImageDimensions(512, 512)))) else 100L
            val wait = QwenDitMemoryWait(hint,
                { coroutineJob?.isActive == false || jobs.jobs.value.any { it.state == JobState.RUNNING && it.cancelRequested } },
                { clock.ms }, { hint - 1 }, { delayMs ->
                    clock.sleeps += delayMs
                    inWait.countDown()
                    check(allowPoll.await(5, TimeUnit.SECONDS))
                    clock.ms += delayMs
                })
            progress(ImageProgress(ImagePhase.PREFIX))
            wait.onProgress(5)
            assertEquals(listOf(100L), clock.sleeps)
            nativeDraining.countDown()
            check(allowNativeReturn.await(5, TimeUnit.SECONDS))
            if (nativeRefusal) throw ImageFailure(ImageError.OUT_OF_MEMORY)
            output.writeText("synthetic native result")
            ImageDimensions(256, 256)
        })
        val id = jobs.enqueue(if (edit) editRequest() else ImageRequest("test", ImageRatio.SQUARE, ImageTier.PICO, 6, 0, true))
        val running = async(Dispatchers.IO) { jobs.run(id) }
        try {
            assertTrue(inWait.await(5, TimeUnit.SECONDS))
            if (cancelService) running.cancel() else assertTrue(jobs.cancel(id))
            allowPoll.countDown()
            assertTrue(nativeDraining.await(5, TimeUnit.SECONDS))
            assertEquals(JobState.RUNNING, jobs.get(id)?.state)
            assertEquals(!cancelService, jobs.get(id)?.cancelRequested)
            assertFalse(running.isCompleted)
            assertFalse(jobs.output(id).exists())
            allowNativeReturn.countDown()
            running.join()
            val (state, error) = when {
                !cancelService -> JobState.CANCELLED to ImageError.CANCELLED
                nativeRefusal -> JobState.FAILED to ImageError.OUT_OF_MEMORY
                else -> JobState.INTERRUPTED to ImageError.INTERRUPTED
            }
            assertEquals(state, jobs.get(id)?.state)
            assertEquals(error, jobs.get(id)?.error)
            assertFalse(jobs.output(id).exists())
            assertFalse(dir.resolve(".$id.part.png").exists())
        } finally {
            allowPoll.countDown()
            allowNativeReturn.countDown()
            running.cancelAndJoin()
        }
    }

    private fun Triple<Int, Int, Int>.flip() = Triple(second, first, third)
}
