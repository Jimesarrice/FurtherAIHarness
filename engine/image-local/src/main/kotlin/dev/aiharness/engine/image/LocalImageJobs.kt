package dev.aiharness.engine.image

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class JobState { QUEUED, RUNNING, COMPLETED, FAILED, INTERRUPTED, CANCELLED;
    val terminal get() = this != QUEUED && this != RUNNING
}
@Serializable
enum class ImagePhase { PRECHECK, TEXT, ENCODE, PREFIX, DENOISE, DECODE, SAVE }
@Serializable
data class ImageProgress(val phase: ImagePhase, val step: Int = 0)
@Serializable
data class ImageJob(
    val id: String, val timeMs: Long, val ratio: ImageRatio, val tier: ImageTier, val steps: Int,
    val seed: Int, val turbo: Boolean, val referenceCount: Int,
    val state: JobState = JobState.QUEUED, val progress: ImageProgress = ImageProgress(ImagePhase.PRECHECK),
    val cancelRequested: Boolean = false, val error: ImageError? = null, val dimensions: ImageDimensions? = null,
)

fun interface LocalImageBackend {
    /** Write to [output] (a private temporary PNG). May block and need to drain after cancellation. */
    suspend fun render(request: ImageRequest, output: File, progress: (ImageProgress) -> Unit): ImageDimensions
}

/** One job slot. Persist metadata only: no prompt or reference paths survive process death. */
class LocalImageJobs(
    private val directory: File, private val backend: LocalImageBackend,
    private val results: File = directory,
    crashPhase: () -> ImagePhase? = { null },
) {
    private val lock = Any()
    private val rows = LinkedHashMap<String, ImageJob>()
    private var pending: ImageRequest? = null
    private val updates = MutableStateFlow<List<ImageJob>>(emptyList())
    val jobs = updates.asStateFlow()

    init {
        check(directory.isDirectory || directory.mkdirs())
        val crashed = crashPhase()
        for (file in directory.listFiles().orEmpty()) {
            if (!file.name.endsWith(".json")) continue
            val job = runCatching { Json.decodeFromString<ImageJob>(file.readText()) }.getOrNull() ?: continue
            if (job.id != file.nameWithoutExtension || !idPattern.matches(job.id)) continue
            if (job.state.terminal) rows[job.id] = job else {
                part(job.id).delete()
                output(job.id).delete()
                persist(job.copy(state = JobState.INTERRUPTED, error = ImageError.INTERRUPTED,
                    progress = if (job.state == JobState.RUNNING && crashed != null) ImageProgress(crashed) else job.progress))
            }
        }
        publish()
    }

    fun get(id: String) = synchronized(lock) { rows[id] }
    fun busy() = synchronized(lock) { rows.values.any { !it.state.terminal } }
    fun output(id: String): File { require(idPattern.matches(id)); return File(results, "$id.png") }
    private fun part(id: String) = File(results, ".$id.part.png")
    suspend fun await(id: String): ImageJob = jobs.first { items -> items.any { it.id == id && it.state.terminal } }.first { it.id == id }

    fun enqueue(request: ImageRequest): String = synchronized(lock) {
        if (busy()) throw ImageFailure(ImageError.BUSY)
        val id = UUID.randomUUID().toString()
        persist(ImageJob(id, System.currentTimeMillis(), request.ratio, request.tier, request.steps,
            request.seed, request.turbo, request.references.size))
        pending = request.copy(references = request.references.toList())
        id
    }

    fun cancel(id: String): Boolean = synchronized(lock) {
        val job = rows[id] ?: return false
        when (job.state) {
            JobState.QUEUED -> { persist(job.copy(state = JobState.CANCELLED, error = ImageError.CANCELLED)); pending = null }
            JobState.RUNNING -> if (!job.cancelRequested) persist(job.copy(cancelRequested = true)) else return false
            else -> return false
        }
        true
    }

    fun failToStart(id: String, error: ImageError = ImageError.SERVICE_START_FAILED) = synchronized(lock) {
        rows[id]?.takeIf { it.state == JobState.QUEUED }?.let {
            persist(it.copy(state = JobState.FAILED, error = error)); pending = null
        }
    }

    suspend fun run(id: String): ImageJob {
        val request = synchronized(lock) {
            val job = requireNotNull(rows[id])
            if (job.state != JobState.QUEUED) return job
            val input = checkNotNull(pending)
            persist(job.copy(state = JobState.RUNNING))
            pending = null
            input
        }
        var dimensions: ImageDimensions? = null
        var failure: ImageError? = null
        try {
            check(results.isDirectory || results.mkdirs())
            dimensions = backend.render(request, part(id)) { progress ->
                synchronized(lock) {
                    val job = rows.getValue(id)
                    if (!job.cancelRequested && job.progress != progress) persist(job.copy(progress = progress))
                }
            }
            // A blocking backend can return normally even after its foreground service was destroyed.
            currentCoroutineContext().ensureActive()
            check(part(id).isFile && part(id).length() > 0)
        } catch (error: ImageFailure) {
            failure = error.code
        } catch (_: OutOfMemoryError) {
            failure = ImageError.OUT_OF_MEMORY
        } catch (_: LinkageError) {
            failure = ImageError.INFERENCE_FAILED
        } catch (_: CancellationException) {
            failure = ImageError.INTERRUPTED
        } catch (_: Exception) {
            failure = ImageError.INFERENCE_FAILED
        }
        return synchronized(lock) {
            val job = rows.getValue(id)
            val finish = when {
                job.cancelRequested -> job.copy(state = JobState.CANCELLED, error = ImageError.CANCELLED)
                failure == ImageError.INTERRUPTED -> job.copy(state = JobState.INTERRUPTED, error = failure)
                failure != null -> job.copy(state = JobState.FAILED, error = failure)
                else -> try {
                    Files.move(part(id).toPath(), output(id).toPath(), ATOMIC_MOVE)
                    job.copy(state = JobState.COMPLETED, progress = ImageProgress(ImagePhase.SAVE, job.steps), dimensions = dimensions)
                } catch (_: Exception) { job.copy(state = JobState.FAILED, error = ImageError.INFERENCE_FAILED) }
            }
            part(id).delete()
            persist(finish)
            finish
        }
    }

    private fun persist(job: ImageJob) {
        val file = File(directory, "${job.id}.json")
        val temp = File(directory, "${job.id}.tmp")
        temp.writeText(Json.encodeToString(ImageJob.serializer(), job))
        Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        rows[job.id] = job
        publish()
    }
    private fun publish() { updates.value = rows.values.sortedByDescending { it.timeMs } }
    private companion object { val idPattern = Regex("[a-f0-9-]{36}") }
}
