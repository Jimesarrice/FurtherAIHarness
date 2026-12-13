package dev.aiharness.device

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.device.speech.Qwen3AsrModelFiles
import dev.aiharness.device.speech.ZipformerStreamingDecoder.LocalModelFiles
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Downloadable or bundled speech model file with its pinned integrity metadata. */
data class SpeechAsset(val path:String,val bytes:Long,val sha256:String,val sources:List<MirrorSource>)

internal data class ZipformerSileroSizes(val zipformerBytes: Long, val sileroBytes: Long) {
    val totalBytes: Long get() = zipformerBytes + sileroBytes
}

internal class VerifiedStreamingModels(val zipformer: LocalModelFiles, val vad: File)
internal class VerifiedTwoPassModels(val zipformer: LocalModelFiles, val vad: File, val qwen: Qwen3AsrModelFiles)
internal enum class TwoPassAssetsUnavailable { BUSY, NOT_READY }
internal enum class StreamingAssetsUnavailable { BUSY, NOT_READY, QWEN_NOT_READY }

internal data class VerifiedSenseVoiceModels(val model: File, val tokens: File, val vad: File?)

internal class PreparedMeetingModels(val qwen: Qwen3AsrModelFiles, val segmentation: File, val embedding: File)
internal enum class PreparedMeetingAssetsUnavailable { BUSY, NOT_READY }

internal sealed interface StreamingSpeechDownload {
    data object Idle : StreamingSpeechDownload
    data class Downloading(
        val filesDone: Int, val filesTotal: Int,
        val bytesDone: Long = 0, val bytesTotal: Long = 0, val bytesPerSec: Long = 0,
        val verifying: Boolean = false,
    ) : StreamingSpeechDownload
    // Keep each terminal instance distinct even if a collector misses a very short download.
    class Completed : StreamingSpeechDownload
    class Cancelled : StreamingSpeechDownload
    class Failed(val message: String? = null) : StreamingSpeechDownload
}

@Singleton
class SpeechAssets internal constructor(
    private val context: Context,
    private val startDownloadService: () -> Unit,
    private val connect: (URL) -> HttpURLConnection,
    private val loadedManifest: () -> DownloadManifest? = DownloadManifests::loadedOrNull,
) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        context,
        { SpeechDownloadService.start(context) },
        { it.openConnection() as HttpURLConnection },
    )

    val root=File(context.filesDir,"speech-models").apply{mkdirs()}
    val progress=MutableStateFlow("")
    private val writeInProgress=MutableStateFlow(false)
    val running=writeInProgress.asStateFlow()
    private val streamingStatus = MutableStateFlow<StreamingSpeechDownload>(StreamingSpeechDownload.Idle)
    internal val streamingDownload = streamingStatus.asStateFlow()
    private val senseVoiceStatus = MutableStateFlow<StreamingSpeechDownload>(StreamingSpeechDownload.Idle)
    internal val senseVoiceDownload = senseVoiceStatus.asStateFlow()
    private val asrStatus = MutableStateFlow<StreamingSpeechDownload>(StreamingSpeechDownload.Idle)
    private val speakerStatus = MutableStateFlow<StreamingSpeechDownload>(StreamingSpeechDownload.Idle)
    private val vadStatus = MutableStateFlow<StreamingSpeechDownload>(StreamingSpeechDownload.Idle)
    private val ttsStatus = MutableStateFlow<StreamingSpeechDownload>(StreamingSpeechDownload.Idle)
    private val customTtsStatus = MutableStateFlow<StreamingSpeechDownload>(StreamingSpeechDownload.Idle)
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val jobLock = Any()
    // A logical reader claim, not a held monitor or a mic/inference reservation. Writers
    // using the job slot fail fast; direct bundle extraction is separately covered below.
    private var verifiedReadInUse = false
    private fun tryBeginWrite() = synchronized(jobLock) {
        !verifiedReadInUse && writeInProgress.compareAndSet(false, true)
    }
    private fun tryBeginVerifiedRead() = synchronized(jobLock) {
        if (verifiedReadInUse || writeInProgress.value) false
        else { verifiedReadInUse = true; true }
    }
    private fun endVerifiedRead() = synchronized(jobLock) { verifiedReadInUse = false }
    private var job:Job?=null
    private val bundleLock=Mutex()
    private val bundledPaths=mapOf("speakers/embedding.onnx" to "speech/campplus.onnx","speakers/segmentation.onnx" to "speech/pyannote-segmentation.int8.onnx")
    private val bundledSizes by lazy{bundledPaths.mapValues{(_,path)->runCatching{context.assets.open(path).use{it.available().toLong()}}.getOrDefault(-1)}}
    private fun bundled(a:SpeechAsset)=bundledSizes[a.path]==a.bytes
    private fun verified(a: SpeechAsset, model: File = file(a.path)) =
        model.isFile && model.length() == a.bytes && File(model.path + ".verified").let { it.isFile && it.readText() == a.sha256 }
    suspend fun prepareBundledSpeaker()=withContext(Dispatchers.IO){bundleLock.withLock{
        for(a in speakers){
        if(!bundled(a) || verified(a))continue
        val out=file(a.path);out.parentFile!!.mkdirs();val part=File(out.path+".bundled")
        val digest=MessageDigest.getInstance("SHA-256")
        try{
            context.assets.open(bundledPaths.getValue(a.path)).use{input->java.io.FileOutputStream(part).use{output->
                val buf=ByteArray(128*1024)
                while(true){ensureActive();val n=input.read(buf);if(n<0)break;digest.update(buf,0,n);output.write(buf,0,n)};output.fd.sync()
            }}
            check(part.length()==a.bytes && digest.digest().joinToString(""){"%02x".format(it)}==a.sha256){"内置说话人模型校验失败：${a.path}"}
            check(part.renameTo(out)){"无法释放内置说话人模型：${a.path}"};file(a.path+".verified").writeText(a.sha256)
        }finally{if(part.exists())part.delete()}
        }
    }}
    fun file(path:String)=File(root,path)
    fun ready(asr:Boolean)=DownloadManifests.loadedOrNull()!=null && manifest(asr).all{verified(it) || bundled(it)}
    fun download(asr:Boolean){
        if(DownloadManifests.loadedOrNull()==null){progress.value="内置下载清单不可用";return}
        val group = if (asr) manifest(true) + speakers else speakers
        val status = if (asr) asrStatus else speakerStatus
        downloadOptIn(group, status, if (asr) "Qwen3-ASR" else "Pyannote / CAM++", legacy = true)
    }

    private fun DownloadManifest.zipformerSileroGroup(): List<SpeechAsset>? =
        if (zipformerAsr.isEmpty() || sileroVad.isEmpty()) null else zipformerAsr + sileroVad

    /** In-memory manifest metadata; no file or network access. */
    internal fun zipformerSileroSizes(): ZipformerSileroSizes? = loadedManifest()?.let {
        if (it.zipformerAsr.isEmpty() || it.sileroVad.isEmpty()) null
        else ZipformerSileroSizes(it.zipformerAsr.sumOf(SpeechAsset::bytes), it.sileroVad.sumOf(SpeechAsset::bytes))
    }

    /** Only checks the published private files on IO; grants no recording, network/upload or JNI access. */
    suspend fun zipformerSileroReady(): Boolean = verifyInstalledSpeech {
        loadedManifest()?.let { verifyStreamingModels(it) }
    } != null

    /** Borrow only the installed, pinned Silero file. Never fetch or prepare missing assets. */
    internal suspend fun withVerifiedCloudVad(use: suspend (File) -> Unit): TwoPassAssetsUnavailable? {
        if (!tryBeginVerifiedRead()) return TwoPassAssetsUnavailable.BUSY
        try {
            val model = withContext(Dispatchers.IO) {
                try {
                    val pin = loadedManifest()?.sileroVad?.singleOrNull() ?: return@withContext null
                    val directory = File(context.filesDir.canonicalFile, root.name)
                    if (root.canonicalFile != directory) return@withContext null
                    val pinned = File(directory, pin.path)
                    val marker = File(pinned.path + ".verified")
                    pinned.takeIf {
                        it.canonicalFile == it && marker.canonicalFile == marker &&
                            marker.length() == pin.sha256.length.toLong() && contentVerified(pin)
                    }
                } catch (_: IOException) { null }
                catch (_: SecurityException) { null }
            } ?: return TwoPassAssetsUnavailable.NOT_READY
            currentCoroutineContext().ensureActive()
            use(model)
            return null
        } finally {
            endVerifiedRead()
        }
    }

    internal suspend fun chatStreamingReady(streamingOnly: Boolean): Boolean {
        if (writeInProgress.value) return false
        val manifest = loadedManifest() ?: return false
        return verifyInstalledSpeech {
            verifyStreamingModels(manifest) != null && (streamingOnly || verifyQwenForStreaming(manifest) != null)
        } == true && !writeInProgress.value
    }

    /** Keep the asset claim through both passes and coroutine cleanup. */
    internal suspend fun withVerifiedTwoPassModels(use: suspend (VerifiedTwoPassModels) -> Unit): StreamingAssetsUnavailable? =
        withChatStreamingModels(requireQwen = true) { models, qwen ->
            use(VerifiedTwoPassModels(models.zipformer, models.vad, checkNotNull(qwen)))
        }

    internal suspend fun withVerifiedStreamingModels(use: suspend (VerifiedStreamingModels) -> Unit): TwoPassAssetsUnavailable? =
        when (withStreamingOnlyModels(use)) {
            StreamingAssetsUnavailable.BUSY -> TwoPassAssetsUnavailable.BUSY
            StreamingAssetsUnavailable.NOT_READY, StreamingAssetsUnavailable.QWEN_NOT_READY -> TwoPassAssetsUnavailable.NOT_READY
            null -> null
        }

    internal suspend fun withStreamingOnlyModels(use: suspend (VerifiedStreamingModels) -> Unit): StreamingAssetsUnavailable? =
        withChatStreamingModels(requireQwen = false) { models, _ -> use(models) }

    private suspend fun withChatStreamingModels(
        requireQwen: Boolean,
        use: suspend (VerifiedStreamingModels, Qwen3AsrModelFiles?) -> Unit,
    ): StreamingAssetsUnavailable? {
        if (!tryBeginVerifiedRead()) return StreamingAssetsUnavailable.BUSY
        try {
            val manifest = loadedManifest() ?: return StreamingAssetsUnavailable.NOT_READY
            val models = verifyInstalledSpeech { verifyStreamingModels(manifest) }
                ?: return StreamingAssetsUnavailable.NOT_READY
            val qwen = if (requireQwen) {
                verifyInstalledSpeech { verifyQwenForStreaming(manifest) }
                    ?: return StreamingAssetsUnavailable.QWEN_NOT_READY
            } else null
            currentCoroutineContext().ensureActive()
            use(models, qwen)
            return null
        } finally {
            endVerifiedRead()
        }
    }

    private suspend fun <M> verifyInstalledSpeech(verify: suspend () -> M?): M? = withContext(Dispatchers.IO) {
        try { verify() } catch (_: IOException) { null } catch (_: SecurityException) { null }
    }

    private suspend fun verifyQwenForStreaming(manifest: DownloadManifest): Qwen3AsrModelFiles? {
        val base = root.canonicalFile
        val qwen = Qwen3AsrModelFiles.resolve { name ->
            manifest.asr.singleOrNull { it.path.substringAfter('/') == name }?.let { File(base, it.path) }
        } ?: return null
        return qwen.takeIf { verifyStreamingFiles(manifest.asr) }
    }

    /**
     * Only borrows already-published meeting files read-only. Hashes without a mic/recorder or
     * inference lease; future callers must acquire the noninteractive deferred inference lease
     * inside [use] and keep it through native cleanup. Do not retain paths, detach work, or
     * call/await bundle preparation from [use].
     */
    internal suspend fun withPreparedMeetingModels(
        use: suspend (PreparedMeetingModels) -> Unit,
    ): PreparedMeetingAssetsUnavailable? {
        currentCoroutineContext().ensureActive()
        // StateFlow notifications from writer transitions can resume an observer inline.
        if (Thread.holdsLock(jobLock) || !tryBeginVerifiedRead()) return PreparedMeetingAssetsUnavailable.BUSY
        try {
            // A job writer can enter bundleLock, and a direct bundle writer needs no job slot.
            // Try only, outside jobLock: never wait for a writer while owning the reader slot.
            if (!bundleLock.tryLock()) return PreparedMeetingAssetsUnavailable.BUSY
            try {
                val models = withContext(Dispatchers.IO) {
                    try { verifyPreparedMeetingModels() }
                    catch (_: IOException) { null }
                    catch (_: SecurityException) { null }
                } ?: return PreparedMeetingAssetsUnavailable.NOT_READY
                currentCoroutineContext().ensureActive()
                use(models)
                currentCoroutineContext().ensureActive()
                return null
            } finally {
                bundleLock.unlock()
            }
        } finally {
            endVerifiedRead()
        }
    }

    private suspend fun verifyPreparedMeetingModels(): PreparedMeetingModels? {
        val manifest = loadedManifest() ?: return null
        val base = File(context.filesDir.toPath().toRealPath().toFile(), root.name)
        if (root.toPath().toRealPath() != base.toPath()) return null
        val asr = manifest.asr.toMutableList()
        val qwen = Qwen3AsrModelFiles.resolve { name ->
            val pin = asr.singleOrNull { it.path == "qwen3-asr-1.7b/$name" } ?: return@resolve null
            asr.remove(pin)
            File(base, pin.path)
        } ?: return null
        if (asr.isNotEmpty() || manifest.speakers.size != 2) return null
        val segmentation = manifest.speakers.singleOrNull { it.path == "speakers/segmentation.onnx" } ?: return null
        val embedding = manifest.speakers.singleOrNull { it.path == "speakers/embedding.onnx" } ?: return null

        // Check publication and path identity for the entire set before the expensive hashes.
        val pinned = (manifest.asr + manifest.speakers).map { it to File(base, it.path) }
        for ((asset, model) in pinned) {
            currentCoroutineContext().ensureActive()
            val marker = File(model.path + ".verified")
            if (model.toPath().toRealPath() != model.toPath() || marker.toPath().toRealPath() != marker.toPath() ||
                marker.length() != asset.sha256.length.toLong() || !verified(asset, model)
            ) return null
        }
        if (!pinned.all { (asset, model) -> hashMatches(asset, model) }) return null
        return PreparedMeetingModels(qwen, File(base, segmentation.path), File(base, embedding.path))
    }

    private suspend fun verifyStreamingModels(manifest: DownloadManifest): VerifiedStreamingModels? {
        val streaming = manifest.zipformerSileroGroup() ?: return null
        val base = root.canonicalFile
        fun role(group: List<SpeechAsset>, matches: (String) -> Boolean): File? =
            group.singleOrNull { matches(it.path.substringAfter('/')) }?.let { File(base, it.path) }
        // The parser pins the exact four names. Resolve by role, not by list order or another path table.
        val zip = manifest.zipformerAsr
        val zipformer = LocalModelFiles(
            role(zip) { it.startsWith("encoder-") } ?: return null,
            role(zip) { it.startsWith("decoder-") } ?: return null,
            role(zip) { it.startsWith("joiner-") } ?: return null,
            role(zip) { it == "tokens.txt" } ?: return null,
        )
        val vad = manifest.sileroVad.singleOrNull()?.let { File(base, it.path) } ?: return null
        if (!verifyStreamingFiles(streaming)) return null
        return VerifiedStreamingModels(zipformer, vad)
    }

    private suspend fun verifyStreamingFiles(group: List<SpeechAsset>): Boolean {
        val base = root.canonicalFile
        // Private manifest files only; don't follow aliases out of their claimed paths.
        for (asset in group) {
            currentCoroutineContext().ensureActive()
            val model = File(base, asset.path)
            val marker = File(base, asset.path + ".verified")
            if (!model.canRead() || model.canonicalFile != model || marker.canonicalFile != marker || !verified(asset)) return false
        }
        return group.all { hashMatches(it, File(base, it.path)) }
    }

    private fun DownloadManifest.senseVoiceGroup(withVad: Boolean): List<SpeechAsset>? {
        if (senseVoice.size != 2 || (withVad && sileroVad.size != 1)) return null
        return senseVoice + if (withVad) sileroVad else emptyList()
    }

    internal fun senseVoiceBytes(): Long? = loadedManifest()?.senseVoiceGroup(withVad = true)?.sumOf { it.bytes }

    /** Fast publication check for entry UI. The actual borrow always verifies content. */
    internal suspend fun senseVoiceReady(withVad: Boolean): Boolean = withContext(Dispatchers.IO) {
        loadedManifest()?.senseVoiceGroup(withVad)?.all { validSenseVoicePath(it) } == true
    }

    private fun validSenseVoicePath(asset: SpeechAsset): Boolean = try {
        val base = File(context.filesDir.canonicalFile, root.name)
        val model = File(base, asset.path)
        val marker = File(model.path + ".verified")
        root.canonicalFile == base && model.canonicalFile == model && marker.canonicalFile == marker &&
            marker.length() == asset.sha256.length.toLong() && verified(asset, model)
    } catch (_: IOException) { false }
      catch (_: SecurityException) { false }

    internal suspend fun withVerifiedSenseVoiceModels(
        withVad: Boolean,
        use: suspend (VerifiedSenseVoiceModels) -> Unit,
    ): TwoPassAssetsUnavailable? {
        if (Thread.holdsLock(jobLock) || !tryBeginVerifiedRead()) return TwoPassAssetsUnavailable.BUSY
        try {
            val models = withContext(Dispatchers.IO) {
                val manifest = loadedManifest() ?: return@withContext null
                val group = manifest.senseVoiceGroup(withVad) ?: return@withContext null
                if (!group.all(::validSenseVoicePath) || !group.all { contentVerified(it) }) return@withContext null
                val model = manifest.senseVoice.singleOrNull { it.path.endsWith("/model.int8.onnx") }
                    ?: return@withContext null
                val tokens = manifest.senseVoice.singleOrNull { it.path.endsWith("/tokens.txt") }
                    ?: return@withContext null
                VerifiedSenseVoiceModels(file(model.path), file(tokens.path), if (withVad) file(manifest.sileroVad.single().path) else null)
            } ?: return TwoPassAssetsUnavailable.NOT_READY
            currentCoroutineContext().ensureActive()
            use(models)
            return null
        } finally {
            endVerifiedRead()
        }
    }

    internal fun downloadSenseVoice() {
        val group = loadedManifest()?.senseVoiceGroup(withVad = true) ?: return
        downloadOptIn(group, senseVoiceStatus, "SenseVoice / Silero", requirePrivatePaths = true)
    }

    internal fun cancelSenseVoice() = cancelOptIn(senseVoiceStatus)

    internal suspend fun deleteSenseVoice() = withContext(Dispatchers.IO) {
        check(tryBeginWrite()) { "语音模型正在使用或更新" }
        try {
            val base = File(context.filesDir.canonicalFile, root.name)
            check(root.canonicalFile == base)
            for (asset in loadedManifest()?.senseVoice.orEmpty()) for (suffix in listOf("", ".part", ".verified")) {
                val target = File(base, asset.path + suffix)
                check(target.canonicalFile == target)
                Files.deleteIfExists(target.toPath())
            }
            notifyStorageChanged()
        } finally {
            writeInProgress.value = false
        }
    }

    /** Explicit on-demand download from a foreground caller; not part of any legacy download. */
    private val semanticStatus = MutableStateFlow<StreamingSpeechDownload>(StreamingSpeechDownload.Idle)
    internal val semanticProgress = semanticStatus.asStateFlow()
    private val ocrStatus = MutableStateFlow<StreamingSpeechDownload>(StreamingSpeechDownload.Idle)
    internal val ocrProgress = ocrStatus.asStateFlow()
    private val storageRevision = MutableStateFlow(0L)
    internal val storageChanges = storageRevision.asStateFlow()
    internal fun notifyStorageChanged() { storageRevision.value++ }
    // OCR has its own asset roles, job and lease. Neither voice nor BGE can cancel or remove it.
    private val ocrAccess = Mutex()
    private var ocrJob: Job? = null
    private val ocrJobLock = Any()

    internal fun downloadSemantic() {
        val group = loadedManifest()?.semantic.orEmpty()
        if (group.isEmpty()) { semanticStatus.value = StreamingSpeechDownload.Failed(); return }
        downloadOptIn(group, semanticStatus, "BGE", requirePrivatePaths = true)
    }

    internal fun cancelSemantic() = cancelOptIn(semanticStatus)

    internal suspend fun verifiedSemantic(): List<File>? {
        val group = loadedManifest()?.semantic.orEmpty()
        return group.takeIf { it.size == 2 && it.all { asset -> validSenseVoicePath(asset) && contentVerified(asset) } }
            ?.map { file(it.path) }
    }

    internal suspend fun <T> withVerifiedOcr(use: suspend (OcrModelFiles) -> T): T {
        if (!ocrAccess.tryLock()) throw OcrEngineException("OCR_BUSY")
        try {
            val models = withContext(Dispatchers.IO) {
                val group = loadedManifest()?.ocr.orEmpty()
                if (group.size != 4 || group.any { !validSenseVoicePath(it) || !contentVerified(it) }) {
                    throw OcrEngineException("OCR_MODEL_NOT_READY")
                }
                fun asset(name: String) = file(group.single { it.path == "ppocrv5-mobile/$name" }.path)
                OcrModelFiles(asset("det.onnx"), asset("rec.onnx"), asset("cls.onnx"), asset("dict.txt"))
            }
            return use(models)
        } finally { ocrAccess.unlock() }
    }

    internal suspend fun ocrStorage(): OcrStorage = withContext(Dispatchers.IO) {
        val group = loadedManifest()?.ocr.orEmpty()
        val base = File(context.filesDir.canonicalFile, root.name)
        val used = group.sumOf { asset -> listOf("", ".part", ".verified").sumOf { suffix ->
            val file = File(base, asset.path + suffix)
            if (file.canonicalFile == file && root.canonicalFile == base) file.length() else 0L
        } }
        OcrStorage(group.sumOf { it.bytes }, used, group.isNotEmpty() && group.all { validSenseVoicePath(it) && contentVerified(it) })
    }

    internal data class OcrStorage(val downloadBytes: Long, val usedBytes: Long, val ready: Boolean)

    internal fun downloadOcr(): Boolean = synchronized(ocrJobLock) {
        if (!ocrAccess.tryLock()) return false
        val group = loadedManifest()?.ocr.orEmpty()
        if (group.isEmpty()) {
            ocrStatus.value = StreamingSpeechDownload.Failed()
            ocrAccess.unlock()
            return true
        }
        ocrStatus.value = StreamingSpeechDownload.Downloading(0, group.size)
        var failure: Exception? = null
        val pending = scope.launch(start = CoroutineStart.LAZY) {
            try {
                transferGroup(group, ocrStatus, requirePrivatePaths = true, report = {})
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure = e }
        }
        ocrJob = pending
        pending.invokeOnCompletion { cause ->
            synchronized(ocrJobLock) {
                ocrJob = null
                ocrStatus.value = when {
                    cause is CancellationException -> StreamingSpeechDownload.Cancelled()
                    failure != null || cause != null -> StreamingSpeechDownload.Failed((failure ?: cause)?.message)
                    else -> StreamingSpeechDownload.Completed()
                }
                ocrAccess.unlock()
            }
        }
        pending.start()
        true
    }

    internal fun cancelOcr() { synchronized(ocrJobLock) { ocrJob }?.cancel() }

    internal suspend fun clearOcr() = withContext(Dispatchers.IO) {
        if (!ocrAccess.tryLock()) throw OcrEngineException("OCR_BUSY")
        try {
            val base = File(context.filesDir.canonicalFile, root.name)
            check(root.canonicalFile == base)
            val targets = loadedManifest()?.ocr.orEmpty().flatMap { asset ->
                listOf("", ".part", ".verified").map { File(base, asset.path + it) }
            }
            check(targets.all { it.canonicalFile == it })
            for (target in targets) Files.deleteIfExists(target.toPath())
            ocrStatus.value = StreamingSpeechDownload.Idle
            notifyStorageChanged()
        } finally { ocrAccess.unlock() }
    }

    fun downloadZipformerSilero() {
        val manifest = loadedManifest()
        if (manifest == null) {
            progress.value = "内置下载清单不可用"
            return
        }
        val group = manifest.zipformerSileroGroup()
        if (group == null) {
            progress.value = "内置下载清单缺少 Zipformer / Silero 资产组"
            return
        }
        downloadOptIn(group, streamingStatus, "Zipformer / Silero")
    }

    internal enum class ModelPack { ASR, SPEAKERS, STREAMING, SENSEVOICE, VAD, TTS, CUSTOM_TTS, SEMANTIC, OCR }

    internal data class PackStorage(val bytes: Long, val ready: Boolean, val removable: Boolean, val bundled: Boolean)

    private fun DownloadManifest.packFiles(pack: ModelPack): List<SpeechAsset> = when (pack) {
        ModelPack.ASR -> asr
        ModelPack.SPEAKERS -> speakers
        ModelPack.STREAMING -> zipformerSileroGroup().orEmpty()
        ModelPack.SENSEVOICE -> senseVoiceGroup(withVad = true).orEmpty()
        ModelPack.VAD -> sileroVad
        ModelPack.TTS -> tts
        ModelPack.CUSTOM_TTS -> customVoiceTts
        ModelPack.SEMANTIC -> semantic
        ModelPack.OCR -> ocr
    }

    // Shared Silero is removed only from its own row.
    private fun DownloadManifest.ownedFiles(pack: ModelPack) = when (pack) {
        ModelPack.STREAMING -> zipformerAsr
        ModelPack.SENSEVOICE -> senseVoice
        else -> packFiles(pack)
    }

    internal fun packStatus(pack: ModelPack) = when (pack) {
        ModelPack.ASR -> asrStatus
        ModelPack.SPEAKERS -> speakerStatus
        ModelPack.STREAMING -> streamingStatus
        ModelPack.SENSEVOICE -> senseVoiceStatus
        ModelPack.VAD -> vadStatus
        ModelPack.TTS -> ttsStatus
        ModelPack.CUSTOM_TTS -> customTtsStatus
        ModelPack.SEMANTIC -> semanticStatus
        ModelPack.OCR -> ocrStatus
    }.asStateFlow()

    internal fun startPack(pack: ModelPack) {
        when (pack) {
            ModelPack.ASR -> loadedManifest()?.asr?.let { downloadOptIn(it, asrStatus, "Qwen3-ASR", legacy = true) } ?: Unit
            ModelPack.SPEAKERS -> download(false)
            ModelPack.STREAMING -> downloadZipformerSilero()
            ModelPack.SENSEVOICE -> downloadSenseVoice()
            ModelPack.VAD -> loadedManifest()?.sileroVad?.takeIf { it.isNotEmpty() }?.let {
                downloadOptIn(it, vadStatus, "Silero VAD", requirePrivatePaths = true)
            } ?: Unit
            ModelPack.TTS -> downloadTts()
            ModelPack.CUSTOM_TTS -> downloadTts(customVoice = true)
            ModelPack.SEMANTIC -> downloadSemantic()
            ModelPack.OCR -> if (!downloadOcr()) throw OcrEngineException("OCR_BUSY") else Unit
        }
    }

    internal fun cancelPack(pack: ModelPack) {
        if (pack == ModelPack.OCR) cancelOcr()
        else synchronized(jobLock) { job.takeIf { packStatus(pack).value is StreamingSpeechDownload.Downloading } }?.cancel()
    }

    internal suspend fun packStorage(): Map<ModelPack, PackStorage> = withContext(Dispatchers.IO) {
        val manifest = loadedManifest() ?: return@withContext emptyMap()
        ModelPack.entries.associateWith { pack ->
            val files = manifest.packFiles(pack)
            PackStorage(
                files.sumOf { it.bytes },
                files.isNotEmpty() && files.all { bundled(it) || validSenseVoicePath(it) },
                manifest.ownedFiles(pack).any { file(it.path).isFile || file(it.path + ".part").isFile },
                files.isNotEmpty() && files.all(::bundled),
            )
        }
    }

    internal suspend fun deletePack(pack: ModelPack) {
        when (pack) {
            ModelPack.ASR -> delete(true)
            ModelPack.SPEAKERS -> delete(false)
            ModelPack.TTS -> deleteTts()
            ModelPack.CUSTOM_TTS -> deleteTts(customVoice = true)
            ModelPack.OCR -> clearOcr()
            ModelPack.SENSEVOICE -> deleteSenseVoice()
            else -> withContext(Dispatchers.IO) {
                dev.aiharness.core.engine.LocalInferenceGuard.maintainModels {
                    check(tryBeginWrite()) { context.getString(dev.aiharness.core.ui.R.string.s7_model_busy) }
                    try {
                        val base = File(context.filesDir.canonicalFile, root.name)
                        check(root.canonicalFile == base)
                        val targets = loadedManifest()?.ownedFiles(pack).orEmpty().flatMap { asset ->
                            listOf("", ".part", ".verified").map { File(base, asset.path + it) }
                        }
                        check(targets.all { it.canonicalFile == it })
                        targets.forEach { Files.deleteIfExists(it.toPath()) }
                        notifyStorageChanged()
                    } finally { writeInProgress.value = false }
                }
            }
        }
    }

    private suspend fun transferGroup(
        group: List<SpeechAsset>, status: MutableStateFlow<StreamingSpeechDownload>,
        requirePrivatePaths: Boolean, legacy: Boolean = false, reuseTts: Boolean = false,
        report: (String) -> Unit = { progress.value = it },
    ) {
        val total = group.sumOf { it.bytes }
        var done = 0L
        for ((index, asset) in group.withIndex()) {
            if (reuseTts) reuseTtsAsset(asset)
            if (legacy && bundled(asset)) prepareBundledSpeaker()
            else transferAsset(asset, connect, trusted = legacy, requireContentHash = !legacy,
                requirePrivatePaths = requirePrivatePaths, report = report,
                bytes = { current, speed, verifying ->
                    status.value = StreamingSpeechDownload.Downloading(index, group.size, done + current, total, speed, verifying)
                })
            done += asset.bytes
            status.value = StreamingSpeechDownload.Downloading(index + 1, group.size, done, total)
        }
    }

    private fun downloadOptIn(
        group: List<SpeechAsset>, status: MutableStateFlow<StreamingSpeechDownload>, label: String,
        requirePrivatePaths: Boolean = false,
        legacy: Boolean = false,
        reuseTts: Boolean = false,
    ) {
        launchDownload("已有模型下载或导入进行中，请完成或取消后重试", group.size, status) {
            transferGroup(group, status, requirePrivatePaths, legacy, reuseTts)
            progress.value = "$label 下载并校验完成"
        }
    }

    private fun launchDownload(
        busyMessage: String,
        streamingFileCount: Int? = null,
        status: MutableStateFlow<StreamingSpeechDownload> = streamingStatus,
        block: suspend () -> Unit,
    ) {
        var failure: Exception? = null
        val pending = synchronized(jobLock) {
            if (!tryBeginWrite()) {
                progress.value = busyMessage
                if (streamingFileCount != null && status.value !is StreamingSpeechDownload.Downloading) {
                    status.value = StreamingSpeechDownload.Failed(busyMessage)
                }
                return
            }
            // Give the service's cancel action a job before it starts, without starting IO yet.
            scope.launch(start = CoroutineStart.LAZY) {
                try { block() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    failure = e
                    progress.value = e.message ?: "下载失败"
                }
            }.also {
                job = it
                if (streamingFileCount != null) status.value = StreamingSpeechDownload.Downloading(0, streamingFileCount)
            }
        }
        try {
            startDownloadService()
        } catch (e: Exception) {
            pending.cancel()
            progress.value = e.message ?: "无法启动下载服务"
            releaseDownload(status, if (streamingFileCount != null) StreamingSpeechDownload.Failed(e.message) else null)
            return
        }
        pending.invokeOnCompletion { reason ->
            if (reason is CancellationException) progress.value = "下载已取消，可续传"
            releaseDownload(status, if (streamingFileCount == null) null else when {
                reason is CancellationException -> StreamingSpeechDownload.Cancelled()
                reason != null || failure != null -> StreamingSpeechDownload.Failed((failure ?: reason)?.message)
                else -> StreamingSpeechDownload.Completed()
            })
        }
        pending.start()
    }

    private fun releaseDownload(status: MutableStateFlow<StreamingSpeechDownload>, streamingResult: StreamingSpeechDownload?) = synchronized(jobLock) {
        job = null
        if (streamingResult != null) status.value = streamingResult
        writeInProgress.value = false
        notifyStorageChanged()
    }

    internal fun cancelZipformerSilero() = cancelOptIn(streamingStatus)

    private fun cancelOptIn(status: MutableStateFlow<StreamingSpeechDownload>) {
        val active = synchronized(jobLock) { job.takeIf { status.value is StreamingSpeechDownload.Downloading } }
        active?.cancel()
    }

    private suspend fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun contentVerified(a: SpeechAsset): Boolean = try {
        verified(a) && hashMatches(a, file(a.path))
    } catch (_: IOException) {
        false
    }

    // Verified-hash cache keyed by size, nanosecond mtime and file key. Only files that have been
    // quiet for a while are cached, so a rewrite inside one timestamp tick is never trusted.
    private val hashCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun stampOf(file: File): String? = try {
        val attrs = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
        "${attrs.size()}:${attrs.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS)}:${attrs.fileKey()}"
    } catch (_: IOException) { null }

    private suspend fun hashMatches(a: SpeechAsset, file: File): Boolean {
        val before = stampOf(file) ?: return false
        val entry = "$before|${a.sha256}"
        if (hashCache[file.path] == entry) return true
        if (sha256(file) != a.sha256) { hashCache.remove(file.path); return false }
        val quiet = System.currentTimeMillis() - file.lastModified() > 2_000L
        if (quiet && stampOf(file) == before) hashCache[file.path] = entry else hashCache.remove(file.path)
        return true
    }

    /** Hashes published speech models on IO so later recordings hit the cache. Takes no reader claim and never blocks a recording. */
    suspend fun warmUpHashes() = withContext(Dispatchers.IO) {
        val m = loadedManifest() ?: return@withContext
        for (a in m.zipformerAsr + m.sileroVad + m.asr + m.speakers + m.senseVoice) {
            ensureActive()
            try { if (verified(a)) hashMatches(a, file(a.path)) }
            catch (_: IOException) { }
            catch (_: SecurityException) { }
        }
    }

    internal suspend fun downloadAsset(a: SpeechAsset, connect: (URL) -> HttpURLConnection = this.connect) {
        check(tryBeginWrite()) { "语音模型正在使用或更新" }
        try { downloadClaimedAsset(a, connect); notifyStorageChanged() } finally { writeInProgress.value = false }
    }

    private suspend fun downloadClaimedAsset(a: SpeechAsset, connect: (URL) -> HttpURLConnection = this.connect) {
        currentCoroutineContext().ensureActive()
        val manifest = DownloadManifests.requireLoaded()
        val trusted = a in manifest.tts || a in manifest.customVoiceTts || a in manifest.asr || a in manifest.speakers
        if(bundled(a)){prepareBundledSpeaker();return}
        transferAsset(a, connect, trusted)
    }

    private suspend fun transferAsset(
        a: SpeechAsset,
        connect: (URL) -> HttpURLConnection,
        trusted: Boolean,
        requireContentHash: Boolean = false,
        requirePrivatePaths: Boolean = false,
        report: (String) -> Unit = { progress.value = it },
        bytes: (Long, Long, Boolean) -> Unit = { _, _, _ -> },
    ) {
        currentCoroutineContext().ensureActive()
        val out=file(a.path)
        val part=File(out.path+".part")
        val marker=File(out.path+".verified")
        if (requirePrivatePaths) {
            val base = File(context.filesDir.canonicalFile, root.name)
            check(root.canonicalFile == base && listOf("", ".part", ".verified").all { suffix ->
                val target = File(base, a.path + suffix)
                target.canonicalFile == target
            }) { "语音模型文件路径不可用" }
        }
        out.parentFile!!.mkdirs()
        if (if (requireContentHash) contentVerified(a) else verified(a)) return
        check(root.usableSpace>a.bytes-part.length()+256L*1024*1024){"存储空间不足"}
        val errors=mutableListOf<String>()
        // A pinned publisher's HTTP URL is a separate attempt.
        val attempts = orderedModelSources(a.sources).flatMap { source ->
            DownloadTransport.attempts(source, trusted).map { source.mirror to it }
        }
        for ((source, attempt) in attempts) {
            currentCoroutineContext().ensureActive()
            val mirror = when (source) {
                DownloadMirror.MODELSCOPE -> "魔塔"
                DownloadMirror.HUGGINGFACE_MIRROR -> "抱脸镜像（hf-mirror.com）"
                DownloadMirror.HUGGINGFACE -> "抱脸官方"
                DownloadMirror.SELF_HOSTED -> "自建托底（${URL(attempt.url).protocol.uppercase()} · ${DownloadTransport.PUBLISHER}）"
                DownloadMirror.OFFICIAL -> "GitHub"
            }
            try{
                report("连接$mirror：${a.path}"+(if(errors.isNotEmpty())"（上一镜像不可用）" else ""))
                if(part.length()>a.bytes)check(part.delete())
                if(part.length()<a.bytes){
                    val start=part.length()
                    val conn = DownloadTransport.open(attempt.url, attempt.pinnedHttpFallback, connect) {
                        it.connectTimeout=15_000;it.readTimeout=15_000
                        it.setRequestProperty("Accept-Encoding", "identity")
                        if(start>0)it.setRequestProperty("Range","bytes=$start-")
                    }
                    try{
                        val code=conn.responseCode;check(code==200 || code==206){"HTTP $code"}
                        if(code==206){
                            val range=conn.getHeaderField("Content-Range").orEmpty()
                            check(range.startsWith("bytes $start-") && range.substringAfter('/')==a.bytes.toString()){"续传范围与模型清单不一致"}
                        }
                        conn.inputStream.use{input->java.io.FileOutputStream(part,code==206 && start>0).use{output->
                            val buf = ByteArray(128 * 1024)
                            var written = if (code == 206) start else 0L
                            var lastBytes = written
                            var last = System.nanoTime()
                            bytes(written, 0, false)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                written += n
                                check(written <= a.bytes) { "下载超出清单大小" }
                                output.write(buf, 0, n)
                                val now = System.nanoTime()
                                val elapsedMs = (now - last) / 1_000_000
                                if (elapsedMs >= 500) {
                                    bytes(written, (written - lastBytes) * 1000 / elapsedMs, false)
                                    report("$mirror · ${a.path} ${written * 100 / a.bytes}%")
                                    last = now
                                    lastBytes = written
                                }
                            }
                            output.fd.sync()
                        }}
                    }finally{conn.disconnect()}
                }
                check(part.length()==a.bytes){"模型文件不完整，可续传"}
                bytes(a.bytes, 0, true)
                report("校验$mirror：${a.path}")
                if(sha256(part)!=a.sha256){part.delete();error("SHA-256 校验失败")}
                currentCoroutineContext().ensureActive()
                // Replace an invalid opt-in file atomically, without deleting it before publication.
                if (requireContentHash && out.exists()) {
                    check(out.isFile) { "无法替换未校验的模型文件" }
                    Files.move(part.toPath(), out.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } else {
                    check(part.renameTo(out)) { "无法完成模型文件" }
                }
                marker.writeText(a.sha256)
                return
            }catch(e:CancellationException){throw e}catch(e:Exception){errors+="$mirror：${e.message}"}
        }
        error("${a.path} 下载失败，保留断点可重试。"+errors.joinToString("；"))
    }
    fun ttsReady(customVoice:Boolean=false)=DownloadManifests.loadedOrNull()!=null && ttsManifest(customVoice).all{verified(it)}
    fun ttsDirectory(customVoice:Boolean=false)=file(if(customVoice)"qwen3-tts-customvoice-0.6b" else "qwen3-tts-0.6b")
    fun hasTtsFiles(customVoice:Boolean=false)=DownloadManifests.loadedOrNull()!=null && ttsManifest(customVoice).any{file(it.path).exists() || file(it.path+".part").exists()}
    private fun reuseTtsAsset(asset:SpeechAsset){
        if(verified(asset))return
        val source=(tts+customVoiceTts).firstOrNull{it.path!=asset.path && it.sha256==asset.sha256 && verified(it)}?:return
        val output=file(asset.path);output.parentFile!!.mkdirs()
        runCatching{java.nio.file.Files.createLink(output.toPath(),file(source.path).toPath());file(asset.path+".verified").writeText(asset.sha256)}
    }
    fun downloadTts(customVoice:Boolean=false){
        if(DownloadManifests.loadedOrNull()==null){progress.value="内置下载清单不可用";return}
        downloadOptIn(ttsManifest(customVoice), if (customVoice) customTtsStatus else ttsStatus,
            "Qwen3-TTS", legacy = true, reuseTts = true)
    }
    suspend fun deleteTts(customVoice:Boolean=false)=withContext(Dispatchers.IO){dev.aiharness.core.engine.LocalInferenceGuard.maintainModels{
        check(tryBeginWrite()){"请先取消或完成下载"}
        try{
            val base=root.canonicalFile
            for(asset in ttsManifest(customVoice))for(suffix in listOf("",".verified",".part")){
                val target=file(asset.path+suffix).canonicalFile
                check(target.toPath().startsWith(base.toPath()) && target!=base)
                if(target.exists())check(target.delete()){"无法删除 ${asset.path}"}
            };progress.value="已删除 Qwen3-TTS 模型"
            notifyStorageChanged()
        }finally{writeInProgress.value=false}
    }}
    fun cancel(){
        val active = synchronized(jobLock) { job }
        active?.cancel()
    }
    fun hasFiles(asr:Boolean)=DownloadManifests.loadedOrNull()!=null && manifest(asr).any{file(it.path).exists() || file(it.path+".part").exists()}
    suspend fun delete(asr:Boolean)=withContext(Dispatchers.IO){dev.aiharness.core.engine.LocalInferenceGuard.maintainModels{
        check(!dev.aiharness.core.engine.LocalInferenceGuard.meetingActive){"请先停止会议及语音验收，再删除模型"}
        check(tryBeginWrite()){"请先完成或取消模型下载、导入"}
        try{
            // Only delete manifest-owned files inside the private model root.
            val base=root.canonicalFile
            for(asset in manifest(asr))for(suffix in listOf("",".verified",".part",".import",".bundled")){
                val target=file(asset.path+suffix).canonicalFile
                check(target.toPath().startsWith(base.toPath()) && target!=base)
                if(target.exists())check(target.delete()){"无法删除 ${asset.path}"}
            }
            progress.value=if(asr)"已删除本地 ASR 模型" else "已删除说话人模型"
            notifyStorageChanged()
        }finally{writeInProgress.value=false}
    }}

    /** Import the exact manifest from an already-authorized shared directory; never trust markers there. */
    suspend fun importVerified(source:File)=withContext(Dispatchers.IO){
        check(tryBeginWrite()){"请先取消或完成下载"}
        try{
        // Claim the writer flag before checking the speech reservation. The short decoder
        // takes that reservation before reading the flag, so neither can miss the other.
        check(!dev.aiharness.core.engine.LocalInferenceGuard.meetingActive){"请先停止会议及语音验收"}
        for(a in asr+speakers){
            val input=File(source,a.path);check(input.isFile && input.length()==a.bytes){"缺少或大小不符：${a.path}"}
            val out=file(a.path);out.parentFile!!.mkdirs();val part=File(out.path+".import")
            val hash=MessageDigest.getInstance("SHA-256")
            input.inputStream().use{i->java.io.FileOutputStream(part).use{o->val buf=ByteArray(128*1024);while(true){ensureActive();val n=i.read(buf);if(n<0)break;hash.update(buf,0,n);o.write(buf,0,n)};o.fd.sync()}}
            if(hash.digest().joinToString(""){"%02x".format(it)}!=a.sha256){part.delete();error("校验失败：${a.path}")}
            check(part.renameTo(out));File(root,a.path+".verified").writeText(a.sha256)
            progress.value="导入 ${a.path}"
        }
        progress.value="模型导入并校验完成"
        notifyStorageChanged()
        }finally{writeInProgress.value=false}
    }
    companion object {
        private val manifest get() = DownloadManifests.requireLoaded()
        val tts get() = manifest.tts
        val customVoiceTts get() = manifest.customVoiceTts
        val asr get() = manifest.asr
        val speakers get() = manifest.speakers
        fun ttsManifest(customVoice: Boolean = false) = if (customVoice) customVoiceTts else tts
        fun manifest(asr: Boolean) = if (asr) manifest.asr else speakers
    }
}
