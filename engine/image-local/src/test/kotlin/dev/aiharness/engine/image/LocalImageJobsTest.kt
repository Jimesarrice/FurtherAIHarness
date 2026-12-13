package dev.aiharness.engine.image

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LocalImageJobsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val request = ImageRequest("a tree", ImageRatio.SQUARE, ImageTier.TINY, 6, 42, true)

    @Test fun validatesParametersAndPublishedEditLimits() {
        assertFails { ImageRequest.parse("p", "5:4", "tiny", 20, 0, false) }
        assertFails { ImageRequest.parse("p", "1:1", "large", 20, 0, false) }
        assertFails { request.copy(steps = 7) }
        assertFails { request.copy(turbo = false, steps = 0) }
        assertFails { request.copy(seed = -1) }
        assertFails { request.copy(references = listOf("a", "b", "c")) }
        assertFails { request.copy(tier = ImageTier.PICO, ratio = ImageRatio.REFERENCE, references = listOf("a")) }
        assertFails { request.copy(references = listOf("a")) }
        assertEquals(6, ImageRequest.parse("p", "16:9", "pico", null, null, true).steps)
        assertEquals(20, ImageRequest.parse("p", "reference", "fast", null, null, false, listOf("a", "b")).steps)
    }

    @Test fun memoryPreflightOnlyEvictsWhenNeededAndRechecks() = runTest {
        var n = 0
        var snapshot = MemorySnapshot(9_000_000_000, false)
        val gate = ImageMemoryCheck({ snapshot }, { n++; snapshot = MemorySnapshot(12_000_000_000, false) })
        assertTrue(gate.admit(request)); assertEquals(0, n)
        snapshot = MemorySnapshot(9_000_000_000, true)
        assertTrue(gate.admit(request)); assertEquals(1, n)
        assertFalse(ImageMemoryCheck({ MemorySnapshot(100, false) }, { n++ }).admit(request))
        assertEquals(2, n)
    }

    @Test fun queuedCancellationDoesNotRunBackend() = runTest {
        val jobs = LocalImageJobs(tmp.newFolder(), LocalImageBackend { _, _, _ -> error("must not run") })
        val id = jobs.enqueue(request)
        assertEquals(JobState.QUEUED, jobs.get(id)?.state)
        assertTrue(jobs.cancel(id))
        assertEquals(JobState.CANCELLED, jobs.run(id).state)
        assertFalse(jobs.cancel(id))
    }

    @Test fun cancellationDrainsAndDiscardsAndExcludesConcurrentJobs() = runTest {
        val drain = CompletableDeferred<Unit>()
        val jobs = LocalImageJobs(tmp.newFolder(), LocalImageBackend { _, output, progress ->
            progress(ImageProgress(ImagePhase.DENOISE, 2))
            drain.await(); output.writeText("discard"); ImageDimensions(512, 512)
        })
        val id = jobs.enqueue(request)
        val running = launch { jobs.run(id) }
        runCurrent()
        assertEquals(JobState.RUNNING, jobs.get(id)?.state)
        assertEquals(2, jobs.get(id)?.progress?.step)
        assertTrue(jobs.cancel(id))
        assertTrue(jobs.get(id)!!.cancelRequested)
        assertEquals(ImageError.BUSY, assertFailsWith<ImageFailure> { jobs.enqueue(request) }.code)
        drain.complete(Unit); running.join()
        assertEquals(JobState.CANCELLED, jobs.get(id)?.state)
        assertFalse(jobs.output(id).exists())
    }

    @Test fun oomDoesNotPoisonBackendAndSuccessPersistsMetadata() = runTest {
        val dir = tmp.newFolder()
        var oom = true
        val backend = LocalImageBackend { req, output, _ ->
            if (oom) { oom = false; throw ImageFailure(ImageError.OUT_OF_MEMORY) }
            assertEquals(42, req.seed)
            output.writeText("image"); ImageDimensions(320, 320)
        }
        val jobs = LocalImageJobs(dir, backend)
        val first = jobs.run(jobs.enqueue(request))
        assertEquals(JobState.FAILED, first.state)
        assertEquals(ImageError.OUT_OF_MEMORY, first.error)
        val second = jobs.run(jobs.enqueue(request))
        assertEquals(JobState.COMPLETED, second.state)
        val reopened = LocalImageJobs(dir, backend)
        assertEquals(ImageDimensions(320, 320), reopened.get(second.id)?.dimensions)
        assertEquals("image", reopened.output(second.id).readText())
    }

    @Test fun serviceDestructionWhileNativeDrainsDoesNotPublishAnImage() = runTest {
        val drain = CompletableDeferred<Unit>()
        val jobs = LocalImageJobs(tmp.newFolder(), LocalImageBackend { _, output, _ ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { drain.await() }
            output.writeText("unpublished")
            ImageDimensions(320, 320)
        })
        val id = jobs.enqueue(request)
        val running = launch { jobs.run(id) }
        runCurrent()
        running.cancel()
        drain.complete(Unit)
        running.join()
        assertEquals(JobState.INTERRUPTED, jobs.get(id)?.state)
        assertFalse(jobs.output(id).exists())
    }

    @Test fun restartMarksQueuedAndRunningInterruptedAndUsesCrashStage() = runTest {
        val dir = tmp.newFolder()
        val drain = CompletableDeferred<Unit>()
        val backend = LocalImageBackend { _, _, progress ->
            progress(ImageProgress(ImagePhase.PREFIX)); drain.await(); error("dead process")
        }
        val jobs = LocalImageJobs(dir, backend)
        val id = jobs.enqueue(request)
        val running = launch { jobs.run(id) }
        runCurrent()
        val recovered = LocalImageJobs(dir, backend) { ImagePhase.DECODE }
        assertEquals(JobState.INTERRUPTED, recovered.get(id)?.state)
        assertEquals(ImagePhase.DECODE, recovered.get(id)?.progress?.phase)
        val queued = recovered.enqueue(request)
        assertEquals(JobState.INTERRUPTED, LocalImageJobs(dir, backend).get(queued)?.state)
        running.cancel(); running.join()
    }
}
