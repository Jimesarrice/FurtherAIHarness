package dev.aiharness.device.image

import android.app.ActivityManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.AppLocalChatModelSource
import dev.aiharness.engine.image.*
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex

@Singleton
class LocalImageRuntime @Inject constructor(
    @ApplicationContext private val context: Context,
    val settings: SettingsStore,
    private val localChat: AppLocalChatModelSource,
) {
    private val modelOperations = Mutex()
    private val modelRoot: File? get() = context.getExternalFilesDir(null)?.let { File(it, "qwen_image21") }
    private val workspace = File(context.filesDir, "agent-files")
    private val fs = SafeFileSystem(workspace)
    private val stateDir = File(workspace, ".tool-state/local-image")
    private val marker = File(stateDir, "native-crash.txt")
    private var backend: QwenImageBackend? = null
    private val memory = ImageMemoryCheck({
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        MemorySnapshot(info.availMem, info.lowMemory || info.availMem <= info.threshold)
    }, localChat::unloadForMeeting)

    val jobs: LocalImageJobs by lazy {
        val results = fs.resolve("generated/local-image", write = true)
        check(results == File(workspace.canonicalFile, "generated/local-image"))
        LocalImageJobs(stateDir, LocalImageBackend { request, output, progress ->
            checkReady(request)
            val result = LocalInferenceGuard.tryWithDeferredExclusive {
                if (!memory.admit(request)) throw ImageFailure(ImageError.OUT_OF_MEMORY)
                val references = request.references.map {
                    val file = fs.requireLocalImage(it)
                    file.path to checkImageBounds(file)
                }
                val active = backend ?: QwenImageBackend(requireModelRoot(), marker) {
                    jobs.jobs.value.any { it.state == JobState.RUNNING && it.cancelRequested }
                }.also { backend = it }
                active.render(request.copy(references = references.map { it.first }), references.map { it.second }, output, progress)
            }
            result ?: throw ImageFailure(ImageError.BUSY)
        }, results) {
            modelRoot?.let { QwenImageBackend(it, marker).crashPhase() }
        }
    }

    suspend fun submit(request: ImageRequest): String = withContext(Dispatchers.IO + NonCancellable) {
        if (!modelOperations.tryLock()) throw ImageFailure(ImageError.BUSY)
        try {
            if (jobs.busy()) throw ImageFailure(ImageError.BUSY)
            ImageModelImporter(requireModelRoot()).recover()
            checkReady(request)
            val id = jobs.enqueue(request)
            try {
                checkNotNull(context.startForegroundService(Intent(context, LocalImageService::class.java).putExtra(LocalImageService.JOB_ID, id))) { "Image service not resolved" }
            } catch (error: RuntimeException) {
                val code = ImageServiceStage.START.report(error)
                jobs.failToStart(id, code)
                throw ImageFailure(code)
            }
            id
        } finally { modelOperations.unlock() }
    }

    suspend fun execute(request: ImageRequest): Pair<ImageJob, File> {
        var id: String? = null
        try {
            // Capture the job ID before delivering cancellation back to a stopped chat turn.
            withContext(NonCancellable) { id = submit(request) }
            val job = jobs.await(checkNotNull(id))
            return job to jobs.output(job.id)
        } catch (error: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) { id?.let(jobs::cancel) }
            throw error
        }
    }

    suspend fun modelStatus(): ModelStatus? = withContext(Dispatchers.IO) {
        modelRoot?.let { root ->
            if (modelOperations.tryLock()) {
                try { ImageModelImporter(root).recover(); ImageModelFiles.inspect(root) }
                finally { modelOperations.unlock() }
            } else ImageModelFiles.inspect(root)
        }
    }

    suspend fun importTree(tree: Uri, progress: (ImportProgress) -> Unit) = changeModel { importer ->
        val job = currentCoroutineContext()[Job]
        importer.install(localModelInputs(context.contentResolver, tree), progress) { job?.isActive == false }
    }

    internal suspend fun deletePack(pack: LocalImagePack) = changeModel { importer ->
        importer.recover()
        val root = requireModelRoot().canonicalFile
        val staging = downloadStaging?.canonicalFile
        for (entry in LocalImageDownloader.files(pack)) {
            val targets = listOfNotNull(File(root, entry.path), staging?.let { File(it, entry.path) },
                staging?.let { File(it, entry.path + ".part") })
            check(targets.all { it == it.canonicalFile })
            targets.forEach { java.nio.file.Files.deleteIfExists(it.toPath()) }
        }
    }

    internal suspend fun packHasFiles(pack: LocalImagePack): Boolean = withContext(Dispatchers.IO) {
        LocalImageDownloader.files(pack).any { entry ->
            modelRoot?.let { File(it, entry.path).isFile } == true ||
                downloadStaging?.let { File(it, entry.path).isFile || File(it, entry.path + ".part").isFile } == true
        }
    }

    /** Sibling of the model folder, on the same volume so finished files move in with a rename. */
    internal val downloadStaging: File? get() = context.getExternalFilesDir(null)?.let { File(it, ".qwen_image21.download") }

    /** Moves verified downloads into the live model folder while no generation can start. */
    internal suspend fun commitDownloaded(staging: File, paths: List<String>) = changeModel { importer ->
        importer.recover()
        val root = requireModelRoot()
        if (!root.isDirectory && !root.mkdirs()) throw ImportFailure(ImportError.IO)
        for (path in paths) {
            val target = File(root, path)
            target.parentFile?.mkdirs()
            java.nio.file.Files.move(File(staging, path).toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }
    }

    private suspend fun changeModel(action: suspend (ImageModelImporter) -> Unit) = withContext(Dispatchers.IO) {
        if (!modelOperations.tryLock()) throw ImageFailure(ImageError.BUSY)
        try {
            if (jobs.busy()) throw ImageFailure(ImageError.BUSY)
            backend?.reset()
            backend = null
            action(ImageModelImporter(requireModelRoot()))
        } finally { modelOperations.unlock() }
    }

    private fun requireModelRoot() = modelRoot ?: throw ImageFailure(ImageError.MODEL_MISSING)

    private suspend fun checkReady(request: ImageRequest) {
        val status = ImageModelFiles.inspect(requireModelRoot())
        if (!status.baseReady || (request.turbo && !status.turboReady) ||
            (request.references.isNotEmpty() && !status.editReady)) throw ImageFailure(ImageError.MODEL_MISSING)
    }

    private fun checkImageBounds(file: File): ImageDimensions {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width !in 1..8192 || height !in 1..8192 || width.toLong() * height > 16_000_000 ||
            bounds.outMimeType !in setOf("image/png", "image/jpeg", "image/webp")) throw ImageFailure(ImageError.WORKSPACE_IMAGE_REQUIRED)
        return ImageDimensions(width, height)
    }
}

private data class TreeEntry(val id: String, val mime: String, val size: Long)

/** Only Android's local storage provider; cloud-backed SAF providers can download on open. */
private fun localModelInputs(resolver: ContentResolver, tree: Uri): List<ModelInput> {
    if (tree.scheme != ContentResolver.SCHEME_CONTENT || tree.authority != "com.android.externalstorage.documents" ||
        !DocumentsContract.isTreeUri(tree)) throw ImportFailure(ImportError.INVALID_FILES)
    fun list(id: String, wanted: Set<String>): Map<String, TreeEntry> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val entries = linkedMapOf<String, TreeEntry>()
        val cursor = resolver.query(uri, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE), null, null, null) ?: throw ImportFailure(ImportError.IO)
        cursor.use {
            while (it.moveToNext()) {
                val name = it.getString(1) ?: continue
                if (name !in wanted) continue
                if (entries.put(name, TreeEntry(it.getString(0), it.getString(2), it.getLong(3))) != null)
                    throw ImportFailure(ImportError.INVALID_FILES)
            }
        }
        return entries
    }
    val names = ImageModelFiles.all
    val root = list(DocumentsContract.getTreeDocumentId(tree), names.filterNot { '/' in it }.toSet() + "text_encoder")
    val text = root["text_encoder"]?.takeIf { it.mime == Document.MIME_TYPE_DIR }
        ?.let { list(it.id, names.filter { '/' in it }.map { it.substringAfter('/') }.toSet()) }.orEmpty()
    return names.mapNotNull { path ->
        val entry = (if ('/' in path) text[path.substringAfter('/')] else root[path]) ?: return@mapNotNull null
        if (entry.mime == Document.MIME_TYPE_DIR) throw ImportFailure(ImportError.INVALID_FILES)
        val document = DocumentsContract.buildDocumentUriUsingTree(tree, entry.id)
        ModelInput(path, entry.size) { resolver.openInputStream(document) ?: throw ImportFailure(ImportError.IO) }
    }
}
