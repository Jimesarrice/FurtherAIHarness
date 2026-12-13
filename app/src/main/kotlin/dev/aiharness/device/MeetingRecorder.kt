package dev.aiharness.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.speech.SenseVoiceDecoder
import javax.inject.Inject
import javax.inject.Singleton
import java.io.File
import dev.aiharness.core.data.archive.SessionWriteBarrier
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal const val MEETING_SENSEVOICE = "senseVoice"
internal const val MEETING_SENSEVOICE_ASSETS = "sensevoice_assets_needed"
internal fun JsonObject.usesSenseVoice(): Boolean = this[MEETING_SENSEVOICE] == JsonPrimitive(true)

data class MeetingRecordingState(val sessionId:String="",val status:String="stopped",val pending:Int=0,val message:String="",val transcript:String="",val senseVoice:Boolean=false)
/** Display-only telemetry; no audio samples or extra files are retained. */
internal data class MeetingCaptureMeter(val sessionId: String, val elapsedMs: Long, val level: Float)

@Singleton
class MeetingRecorder internal constructor(
    val files:MeetingFiles,
    val assets:SpeechAssets,
    private val runtime:Runtime,
    private val scope:CoroutineScope,
    private val chunks:MeetingPendingChunks=MeetingPendingChunks(),
){
    @Inject constructor(
        @ApplicationContext context:Context,
        files:MeetingFiles,
        assets:SpeechAssets,
        speech:MeetingSpeechEngine,
        online:AppOnlineAudioService,
        localModels:AppLocalChatModelSource,
    ):this(files,assets,Runtime(
        checkPermission={check(ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED){"需要麦克风权限"}},
        available={local->assets.ready(false) && if(local)assets.ready(true) else speech.canUploadAudio() && online.isAvailable()},
        unloadForMeeting=localModels::unloadForMeeting,
        openMic=::openMeetingMicrophone,
        transcribe=speech::transcribe,
        releaseSpeech=speech::release,
        fastReady={assets.senseVoiceReady(withVad=true)},
        withFastSpeech=SenseVoiceDecoder(assets, localModels).let { decoder ->
            { consume -> decoder.withPrepared(withVad=true) { recognizer, vad ->
                consume { pcm -> decoder.meeting(pcm,recognizer,checkNotNull(vad)).map {
                    MeetingUtterance(it.startMs,it.endMs,"SenseVoice 快速",it.text)
                }}
            }}
        },
    ),CoroutineScope(SupervisorJob()+Dispatchers.IO))

    internal class Runtime(
        val checkPermission:()->Unit,
        val available:suspend (Boolean)->Boolean,
        val unloadForMeeting:suspend ()->Unit,
        val openMic:()->Microphone,
        val transcribe:suspend (String,ShortArray,Boolean)->List<MeetingUtterance>,
        val releaseSpeech:()->Unit,
        val fastReady:suspend ()->Boolean={false},
        val withFastSpeech:suspend (suspend (suspend (ShortArray)->List<MeetingUtterance>)->Unit)->Unit={
            throw SenseVoiceDecoder.AssetsMissing()
        },
    )

    internal interface Microphone {
        suspend fun read(buffer:ShortArray,offset:Int,length:Int):Int
        fun stop()
        fun release()
    }

    val state=MutableStateFlow(MeetingRecordingState())
    private val mutableMeter = MutableStateFlow<MeetingCaptureMeter?>(null)
    internal val meter = mutableMeter.asStateFlow()
    private val foregroundCommand = MutableStateFlow<MeetingRecordingForeground.Command?>(null)
    internal val foregroundCapture = foregroundCommand.asStateFlow()
    private val commands=Mutex()
    @Volatile private var capture:Job?=null
    @Volatile private var worker:Job?=null
    @Volatile private var workerFailure:Exception?=null
    @Volatile private var mic:Microphone?=null
    @Volatile private var recording=false
    // The commands mutex serializes owners. Capture/worker callbacks carry this exact run.
    @Volatile private var run:MeetingPendingChunks.Run?=null
    private val active get()=run?.sessionId.orEmpty()
    // Guarded by commands. The start command's Job is a handle to a specific capture, not an ID.
    private class DeferredSource(
        val owner: MeetingPendingChunks.Run,
        val start: Job,
        val identity: MeetingDeferredDrainPolicy.Source,
        val created: JsonPrimitive,
        val segment: Int,
    ) {
        fun matches(meta: JsonObject): Boolean =
            meta["session"] == JsonPrimitive(owner.sessionId) && meta["created"] == created &&
                meta["segment"] == JsonPrimitive(segment) &&
                !meta.usesSenseVoice() && meta["local"] == JsonPrimitive(true) && meta["retain"] == JsonPrimitive(false)
    }
    @Volatile private var deferredSource: DeferredSource? = null
    private var ownsGuard=false
    @Volatile private var visibleSession:String?=null
    private val recovery=scope.launch{
        commands.withLock{files.recover();files.ids().forEach{id->
            try{files.project(id)}catch(_:MeetingPlaybackRevocationFailure){
                android.util.Log.w("MeetingRecorder","Managed meeting recovery skipped: playback metadata revocation failed")
                return@forEach
            }catch(_:MeetingDeferredWithdrawalFailure){
                android.util.Log.w("MeetingRecorder","Managed meeting recovery skipped: deferred withdrawal incomplete")
                return@forEach
            }
            if(visibleSession!=id)files.deleteIfEmpty(id)
        }}
    }
    fun onVisibleSessionChanged(id:String?){
        val previous=visibleSession;visibleSession=id
        if(previous!=null && previous!=id)scope.launch{recovery.join();commands.withLock{
            if(visibleSession!=previous && active!=previous)files.deleteIfEmpty(previous)
        }}
    }
    private fun acquireGuard(){LocalInferenceGuard.beginMeeting();ownsGuard=true}
    private fun releaseGuard(){if(ownsGuard){ownsGuard=false;LocalInferenceGuard.endMeeting()}}
    suspend fun available(local:Boolean)=runtime.available(local)
    private suspend fun beginRun(id:String,fromCapture:Boolean,trackDeferredTail:Boolean=false):MeetingPendingChunks.Run {
        check(run==null)
        LocalInferenceGuard.prepare(local=false)
        acquireGuard()
        return try{
            if(!LocalInferenceGuard.concurrentAllowed)withContext(NonCancellable){runtime.unloadForMeeting()}
            val owner=chunks.begin(id,trackDeferredTail)
            try{if(fromCapture)files.beginPlaybackRun(owner)}catch(t:Throwable){chunks.end(owner);throw t}
            owner.also{run=it}
        }catch(t:Throwable){releaseGuard();throw t}
    }
    // Called with commands held and capture joined (or never started).
    @Synchronized private fun endRun(owner:MeetingPendingChunks.Run){
        if(run!==owner)return
        files.playbackMetadata.end(owner);chunks.end(owner);deferredSource=null;run=null;releaseGuard()
        foregroundCommand.value = null
    }
    fun observe(id:String){scope.launch{if(files.canUseActiveMeeting(id) && (active.isBlank() || active==id))publish(id)}}
    private fun pending(id:String)=files.dir(id).listFiles().orEmpty().filter{it.name.startsWith("pending-") && it.extension=="wav"}.sortedBy{it.name}
    private fun publish(id:String,message:String=""){
        val meta=files.meta(id)
        val status=meta["status"]!!.jsonPrimitive.content
        state.value=MeetingRecordingState(id,status,pending(id).size,message,files.transcript(id),meta.usesSenseVoice())
    }
    private fun publishFastAssetsNeeded(id:String,persist:Boolean){
        if(persist)files.update(id,"status" to JsonPrimitive(MEETING_SENSEVOICE_ASSETS))
        val previous=state.value.takeIf{it.sessionId==id}
        if(previous?.status in setOf("paused","recording","draining") && !persist){
            state.value=checkNotNull(previous).copy(message=MEETING_SENSEVOICE_ASSETS)
        }else{
            state.value=MeetingRecordingState(id,MEETING_SENSEVOICE_ASSETS,pending(id).size,
                MEETING_SENSEVOICE_ASSETS,files.transcript(id),true)
        }
    }
    private fun reportDeferredWithdrawal(id: String, failure: MeetingDeferredWithdrawalFailure) {
        // Do not render or mutate the original just to report a denied managed action.
        val previous = state.value
        state.value = (if (previous.sessionId == id) previous else MeetingRecordingState(id, "stopped"))
            .copy(message = failure.message.orEmpty())
    }
    private suspend fun withManualCommands(
        expected: MeetingFiles.DeferredSource?, foreground: MeetingRecordingForeground? = null, action: suspend () -> Unit,
    ) {
        if (expected == null) {
            commands.withLock { action() }
        } else if (commands.tryLock()) {
            try { action() } finally { commands.unlock() }
        } else {
            // A deferred executor can own commands through JNI. Request cancellation before
            // waiting for that lease; it releases only when native work has fully unwound.
            if (foreground == null) expected.stopDeferredRunner()
            else foreground.ifOpen(expected::stopDeferredRunner)
            commands.withLock { action() }
        }
    }
    private fun launchSessionCommand(id: String, action: suspend kotlinx.coroutines.CoroutineScope.() -> Unit): Job {
        val lease = SessionWriteBarrier.tryWrite(id)
        if (lease == null) {
            state.value = MeetingRecordingState(id, "error", message = SessionWriteBarrier.Busy().message.orEmpty())
            return Job().apply { complete() }
        }
        return scope.launch(block = action).also { it.invokeOnCompletion { lease.close() } }
    }

    fun start(id:String,local:Boolean,retain:Boolean):Job=start(id,local,retain,null)
    internal fun start(id:String,local:Boolean,retain:Boolean,foreground: MeetingRecordingForeground?,senseVoice:Boolean=false):Job=launchSessionCommand(id){recovery.join()
        if(foreground?.open == false)return@launchSessionCommand
        val expected=files.deferredWithdrawalTarget(id)
        withManualCommands(expected, foreground){
        if(foreground?.open == false)return@withManualCommands
        var started:MeetingPendingChunks.Run?=null
        var micLease: AutoCloseable? = null
        var captureJob: Job? = null
        try{
            check(active.isBlank() || active==id){"另一场会议正在录音或转写"}
            check(capture?.isActive!=true){"录音已开始"}
            check(run?.let{chunks.isFenced(it)}!=true){"请等待当前录音结束"}
            check(worker?.isActive!=true || (workerFailure==null && files.meta(id)["status"]?.jsonPrimitive?.content=="paused")) {"请等待待处理转写完成"}
            check(files.canUseActiveMeeting(id)) { "会议不在活跃列表" }
            val old=files.meta(id)
            val resume=old["status"]?.jsonPrimitive?.content=="paused"
            // A paused segment and any uncommitted WAVs keep their original routing and retention.
            val pinned=resume || pending(id).isNotEmpty()
            val fast=if(pinned)old.usesSenseVoice() else senseVoice
            val useLocal=if(pinned)old["local"]!!.jsonPrimitive.boolean else local
            val keepAudio=if(pinned)old["retain"]!!.jsonPrimitive.boolean else retain
            runtime.checkPermission()
            if(fast && !runtime.fastReady()){
                publishFastAssetsNeeded(id,persist=!resume && pinned)
                return@withManualCommands
            }
            if(!fast)check(available(useLocal)){"请配置可用在线 ASR 或下载本地 ASR，并下载说话人区分模型"}
            micLease = files.playbackGate.reserveMic()
            files.prepareManualDeferredMutation(id,expected)
            files.resumeRestoredMeeting(id)
            val created=(old["created"] as? JsonPrimitive)?.takeIf{it.longOrNull?.let{time->time>0}==true}
            val track=run==null && useLocal && !fast && !keepAudio && created!=null && old["session"]==JsonPrimitive(id) &&
                old["status"]==JsonPrimitive("stopped") && runCatching{
                    files.dir(id).list()?.none{it.startsWith("pending-")}==true
                }.getOrDefault(false)
            val owner=run?.also{
                check(resume){"请等待当前录音结束"}
                chunks.abandonDeferredTail(it);deferredSource=null
            } ?: beginRun(id,fromCapture=true,trackDeferredTail=track).also{started=it}
            val segment=old["segment"]!!.jsonPrimitive.int+(if(resume)0 else 1)
            if(track)deferredSource=DeferredSource(owner,coroutineContext.job,
                MeetingDeferredDrainPolicy.Source(id,UUID.randomUUID().toString()),checkNotNull(created),segment)
            files.update(id,"status" to JsonPrimitive("recording"),"local" to JsonPrimitive(!fast && useLocal),"retain" to JsonPrimitive(keepAudio),
                "segment" to JsonPrimitive(segment),MEETING_SENSEVOICE to JsonPrimitive(fast))
            if(!resume)files.append(id,"segment-$segment","\n## 录音段 $segment · ${java.time.Instant.now()}${if(fast) " · SenseVoice 快速" else ""}\n")
            else files.append(id,"resume-${System.currentTimeMillis()}","\n> 恢复录音（仍为第 $segment 段）\n")
            publish(id)
            recording=true
            // Do not open the microphone until the fast worker has verified and opened its models.
            val prepared = if (fast && worker?.isActive != true) CompletableDeferred<Boolean>() else null
            val job=scope.launch(start=CoroutineStart.LAZY){
                try{
                    if (!fast || ((prepared == null || prepared.await()) && recording)) captureAudio(owner,segment,keepAudio)
                }catch(e:Exception){
                    if(run===owner){
                        chunks.abandonDeferredTail(owner)
                        recording=false;files.update(id,"status" to JsonPrimitive("interrupted"));files.append(id,"capture-error-${System.currentTimeMillis()}","\n> 录音中断：${e.message}\n");publish(id,e.message?:"录音失败")
                    }
                }finally{if(run===owner)recording=false}
            }
            captureJob = job
            val lease = checkNotNull(micLease)
            job.invokeOnCompletion { lease.close() }
            micLease = null // Owned by capture, including cancellation before the lazy body starts.
            capture=job
            startWorker(owner, prepared)
            job.start()
            foregroundCommand.value = foreground?.let { MeetingRecordingForeground.Command(it, coroutineContext.job, id, track) }
        }catch(e:MeetingDeferredWithdrawalFailure){reportDeferredWithdrawal(id,e)}catch(e:Exception){
            captureJob?.cancel()
            started?.let{endRun(it)}
            if(run!=null){publish(active,e.message?:"无法开始录音")}
            else state.value=MeetingRecordingState(id,"error",message=e.message?:"无法开始录音",transcript=files.transcript(id))
        }finally{micLease?.close()}
    }}
    private suspend fun captureAudio(owner:MeetingPendingChunks.Run,segment:Int,retain:Boolean){
        val id=owner.sessionId
        check(chunks.isLive(owner))
        val r=runtime.openMic()
        mic=r
        try{
            var offset=files.reconcileOffset(id)
            val block=ShortArray(160000);var count=0
            mutableMeter.value = MeetingCaptureMeter(id, offset, 0f)
            fun flush(){if(count==0)return
                val duration=count*1000L/16000
                check(files.dir(id).usableSpace>128L*1024*1024){"剩余空间不足，已停止录音"}
                val target=File(files.dir(id),"pending-${offset.toString().padStart(14,'0')}-$segment.wav")
                val source=deferredSource?.takeIf{it.owner===owner}
                if(source!=null && !runCatching{files.playbackMetadata.isLive(owner) && source.matches(files.meta(id))}.getOrDefault(false))
                    chunks.abandonDeferredTail(owner)
                chunks.publish(owner,target,offset+duration,block.copyOf(count),retain)
                offset+=duration;files.update(id,"offset" to JsonPrimitive(offset));count=0
                startWorker(owner)
                if(!chunks.isFenced(owner) && pending(id).size>=MAX_MEETING_PENDING_CHUNKS){recording=false;files.update(id,"status" to JsonPrimitive("paused"));files.append(id,"backpressure-$offset","\n> 转写积压已达约2分钟，录音自动暂停。处理完成后可继续。\n")}
                publish(id)
            }
            try{while(recording){val n=r.read(block,count,minOf(1600,block.size-count));if(n<0){chunks.abandonDeferredTail(owner);if(!recording)break;error("麦克风读取失败：$n")};if(n==0)continue
                var peak = 0
                for (index in count until count + n) peak = maxOf(peak, kotlin.math.abs(block[index].toInt()))
                count += n
                mutableMeter.value = MeetingCaptureMeter(id, offset + count * 1000L / 16000, peak / 32768f)
                val quiet=count>=80000 && (count-4800 until count).all{kotlin.math.abs(block[it].toInt())<500}
                if(count==block.size || quiet)flush()
            }}
            finally{runCatching{r.stop()}.onFailure{chunks.abandonDeferredTail(owner)};flush()}
        }finally{
            mutableMeter.value?.takeIf { it.sessionId == id }?.let { mutableMeter.value = it.copy(level = 0f) }
            mic=null;r.release()
        }
    }
    /**
     * Explicit stop of the capture identified by the Job returned from start(). An ineligible or
     * stale request is a no-op. Once fenced, stop completes even if the caller is cancelled, and
     * any remaining WAVs stay manual-only unless the complete stopped tail can be attested.
     */
    internal suspend fun stopForDeferredOffer(expectedStart: Job, expiresAtElapsedMs: Long): MeetingFiles.DeferredSource? =
        (stopForDeferredOffer(expectedStart, expiresAtElapsedMs, null) as? MeetingDeferredStop.Offer)?.source

    internal suspend fun stopForDeferredOffer(expected: MeetingRecordingForeground.Command, expiresAtElapsedMs: Long): MeetingDeferredStop =
        stopForDeferredOffer(expected.start, expiresAtElapsedMs, expected)

    private suspend fun stopForDeferredOffer(
        expectedStart: Job, expiresAtElapsedMs: Long, expected: MeetingRecordingForeground.Command?,
    ): MeetingDeferredStop = withContext(Dispatchers.IO) {
            val caller = currentCoroutineContext()
            val source = commands.withLock {
                caller.ensureActive()
                val source = deferredSource ?: return@withContext MeetingDeferredStop.NotStopped
                if (expected != null && (foregroundCommand.value !== expected || !expected.foreground.open))
                    return@withContext MeetingDeferredStop.NotStopped
                val owner = source.owner
                val id = owner.sessionId
                if (source.start !== expectedStart || run !== owner || !recording || capture?.isActive != true ||
                    workerFailure != null || worker?.isActive != true || expiresAtElapsedMs <= android.os.SystemClock.elapsedRealtime() ||
                    !runCatching {
                        val meta = files.meta(id)
                        files.playbackMetadata.isLive(owner) && source.matches(meta) && meta["status"] == JsonPrimitive("recording")
                    }.getOrDefault(false) || !chunks.fenceForDeferredStop(owner)
                ) return@withContext MeetingDeferredStop.NotStopped
                withContext(NonCancellable) {
                    recording = false
                    runCatching { mic?.stop() }.onFailure { chunks.abandonDeferredTail(owner) }
                    capture?.let { job ->
                        job.join()
                        if (job.isCancelled) chunks.abandonDeferredTail(owner)
                    }
                    capture = null
                    try {
                        val meta = files.meta(id)
                        if (!source.matches(meta) || meta["status"] != JsonPrimitive("recording"))
                            chunks.abandonDeferredTail(owner)
                        files.update(id, "status" to JsonPrimitive("draining"))
                        files.append(id, "draining-${System.currentTimeMillis()}", "\n> 停止录音 · ${java.time.Instant.now()}\n")
                        publish(id)
                    } catch (_: Exception) {
                        chunks.abandonDeferredTail(owner)
                    }
                }
                source to checkNotNull(worker)
            }
            // The worker's finally reacquires commands. Keep the capture owner reserved, but
            // release the mutex until the only already-admitted ASR and its file work finish.
            val offer = withContext(NonCancellable) {
                val (captureSource, admittedWorker) = source
                admittedWorker.join()
                commands.withLock {
                    finishDeferredStop(captureSource, admittedWorker, expiresAtElapsedMs, caller[Job]?.isActive == true)
                }
            }
            caller.ensureActive()
            offer?.let { MeetingDeferredStop.Offer(it) } ?: MeetingDeferredStop.StoppedWithoutOffer
        }

    private suspend fun finishDeferredStop(
        source: DeferredSource, finishedWorker: Job, expiresAtElapsedMs: Long, callerActive: Boolean,
    ): MeetingFiles.DeferredSource? {
        val owner = source.owner
        if (run !== owner || worker !== finishedWorker || !chunks.isFenced(owner)) return null
        val id = owner.sessionId
        try {
            // Attempt cleanup even when the worker or a stop-side I/O operation failed.
            val failure = workerFailure
            val speechReleased = runCatching { runtime.releaseSpeech() }.isSuccess
            val failed = failure != null || !speechReleased || finishedWorker.isCancelled
            files.update(id, "status" to JsonPrimitive(if (failed) "failed" else "stopped"))
            publish(id, failure?.let { "转写失败，待处理音频已保留：${it.message}。点击重试；若放弃，请删除缓存。" }.orEmpty())
            if (visibleSession != id) files.deleteIfEmpty(id)
            if (failed || mic != null || !callerActive) return null
            return files.pinStoppedDeferredSource(chunks, owner) { meta, tail ->
                if (!source.matches(meta) || expiresAtElapsedMs <= android.os.SystemClock.elapsedRealtime()) null
                else MeetingDeferredTickets.Offer.fromStoppedRun(source.identity,
                    MeetingDeferredDrainPolicy.Route.LocalOnly, false, expiresAtElapsedMs, tail)
            }
        } catch (_: Exception) {
            return null
        } finally {
            worker = null
            endRun(owner)
        }
    }

    fun pause(){control(false)}
    fun stop(){control(true)}
    internal fun controlMeeting(sessionId: String, stop: Boolean) =
        control(stop) { active == sessionId && state.value.let {
            it.sessionId == sessionId && (it.status == "recording" || (stop && it.status == "paused"))
        } }

    internal fun controlForeground(expected: MeetingRecordingForeground.Command, stop: Boolean) =
        control(stop) { foregroundCommand.value === expected && expected.foreground.open }

    internal fun teardownForeground(foreground: MeetingRecordingForeground): Job {
        foreground.close()
        return control(true) { foreground.owns(foregroundCommand.value) }
    }

    private fun control(stop:Boolean, matches: (() -> Boolean)? = null) = scope.launch{commands.withLock{
        val owner=run?:return@withLock
        if(matches?.invoke()==false || chunks.isFenced(owner))return@withLock
        if(matches!=null && state.value.let{it.sessionId==owner.sessionId && it.status=="draining"})return@withLock
        chunks.abandonDeferredTail(owner);deferredSource=null
        val id=owner.sessionId
        recording=false;runCatching{mic?.stop()};capture?.join();capture=null
        val status=if(stop)"draining" else "paused"
        files.update(id,"status" to JsonPrimitive(status));files.append(id,"${status}-${System.currentTimeMillis()}","\n> ${if(stop)"停止录音" else "暂停录音"} · ${java.time.Instant.now()}\n")
        publish(id);startWorker(owner)
    }}
    fun retry(id:String):Job=retry(id,null)
    internal fun retry(id:String,foreground: MeetingRecordingForeground?):Job=launchSessionCommand(id){recovery.join()
        if(foreground?.open == false)return@launchSessionCommand
        val expected=files.deferredWithdrawalTarget(id)
        withManualCommands(expected, foreground){
        if(foreground?.open == false)return@withManualCommands
        var started:MeetingPendingChunks.Run?=null
        try{
            check(active.isBlank() || active==id){"另一会议仍在运行"}
            check(run?.let{chunks.isFenced(it)}!=true){"请等待当前录音结束"}
            check(worker?.isActive!=true && capture?.isActive!=true){"正在转写或录音"}
            if (!files.canUseActiveMeeting(id)) return@withManualCommands
            if(files.meta(id).usesSenseVoice() && !runtime.fastReady()){
                publishFastAssetsNeeded(id,persist=true)
                return@withManualCommands
            }
            files.prepareManualDeferredMutation(id,expected)
            files.resumeRestoredMeeting(id)
            // An in-process paused run keeps its generation. After failure/recovery, a new drain
            // owns the worker but never creates receipts from files already on disk.
            val owner=run ?: beginRun(id,fromCapture=false).also{started=it}
            chunks.abandonDeferredTail(owner);deferredSource=null
            files.playbackMetadata.end(owner) // An explicit retry cannot issue metadata.
            files.update(id,"status" to JsonPrimitive("draining"));publish(id);startWorker(owner)
            foregroundCommand.value = foreground?.let { MeetingRecordingForeground.Command(it, coroutineContext.job, id, false) }
        }catch(e:MeetingDeferredWithdrawalFailure){reportDeferredWithdrawal(id,e)}
        catch(e:Exception){started?.let{endRun(it)};publish(id,e.message?:"无法重试")}
    }}
    @Synchronized private fun startWorker(owner:MeetingPendingChunks.Run, prepared:CompletableDeferred<Boolean>?=null){
        if(run!==owner || chunks.isFenced(owner) || worker?.isActive==true)return
        workerFailure=null
        val job=scope.launch(start=CoroutineStart.LAZY){
            val id=owner.sessionId
            var failure:Exception?=null
            val drain:suspend (suspend (ShortArray)->List<MeetingUtterance>) -> Unit = { transcribe ->
                while(run===owner && !chunks.isFenced(owner)){
                    val f=pending(id).firstOrNull()
                    if(f==null){
                        val status=files.meta(id)["status"]!!.jsonPrimitive.content
                        if(recording || status in setOf("recording","paused")){delay(250);continue}
                        // A stop may have finished its final flush since the first listing.
                        if(pending(id).isNotEmpty())continue
                        break
                    }
                    val selected=chunks.select(owner,f)
                    if(selected==null){delay(250);continue}
                    val m=files.meta(id);val offset=f.name.removePrefix("pending-").substringBefore('-').toLong()
                    val source=deferredSource?.takeIf{it.owner===owner}
                    if(source!=null && !source.matches(m))chunks.abandonDeferredTail(owner)
                    val retain=m["retain"]!!.jsonPrimitive.boolean
                    var staged:MeetingPendingChunkReceipt.VerifiedWav.StagedArchiveChunk?=null
                    var journalSpans:MeetingJournalUtteranceSpans?=null
                    if(!files.committed(id,f.name)){
                        val decoded=chunks.decodeWithLineage(selected)
                        check(chunks.isLive(owner))
                        val result=try{transcribe(decoded.pcm)}finally{decoded.pcm.fill(0)}
                        currentCoroutineContext().ensureActive()
                        check(chunks.isLive(owner))
                        val end=offset+decoded.pcm.size*1000L/16000
                        val rendered=if(retain && decoded.verified!=null)try{
                            MeetingJournalUtteranceSpans.render(f.name,offset,end,result)
                        }catch(_:Exception){null}else null
                        val text=rendered?.text ?: result.joinToString("\n"){"[${stamp(offset+it.startMs)}–${stamp(offset+it.endMs)}] ${it.speaker}：${it.text}"}
                        val fresh=files.append(id,f.name,text,end,speech=text.isNotBlank())
                        if(fresh && retain){
                            staged=try{decoded.verified?.stageArchive(result)}catch(_:Exception){null}
                            journalSpans=rendered?.candidate
                        }
                    }
                    files.project(id)
                    if(retain){
                        val archive=File(f.parentFile,f.name.replace("pending-","audio-"))
                        check(f.renameTo(archive)){"音频归档失败"}
                        staged?.let{files.publishPlayback(owner,archive,it,journalSpans)}
                    }else check(f.delete()){"缓存删除失败"}
                    publish(id)
                }
            }
            try{
                val meta=files.meta(id)
                if(meta.usesSenseVoice())runtime.withFastSpeech { transcribe ->
                    currentCoroutineContext().ensureActive()
                    prepared?.complete(true)
                    drain(transcribe)
                } else drain{runtime.transcribe(id,it,meta["local"]!!.jsonPrimitive.boolean)}
            }catch(e:Exception){
                if(run===owner){
                    failure=e;workerFailure=e;recording=false;runCatching{mic?.stop()}
                }
                if(e is CancellationException)throw e
            }catch(_:LinkageError){
                if(run===owner){
                    failure=IllegalStateException("本机语音引擎不可用")
                    workerFailure=failure;recording=false;runCatching{mic?.stop()}
                }
            }
            finally{
                // Stop/pause may already be waiting for capture under commands.
                prepared?.complete(false)
                withContext(NonCancellable){commands.withLock{
                if(run!==owner || chunks.isFenced(owner))return@withLock // Explicit stop owns terminal cleanup.
                val status=if(failure==null)runCatching{files.meta(id)["status"]?.jsonPrimitive?.content}.getOrNull() else null
                if(failure!=null || (!recording && status !in setOf("recording","paused"))){
                    // Stop again under commands in case a resume was already in progress when
                    // the worker failed. Capture never takes commands; drain its final flush.
                    if(failure!=null){recording=false;runCatching{mic?.stop()}}
                    capture?.join();capture=null
                    try{
                        try{runtime.releaseSpeech()}finally{endRun(owner)}
                        if(failure is SenseVoiceDecoder.AssetsMissing)publishFastAssetsNeeded(id,persist=true)
                        else{
                            files.update(id,"status" to JsonPrimitive(when(failure){
                                null -> "stopped"
                                is CancellationException -> "interrupted"
                                else -> "failed"
                            }))
                            publish(id,failure?.takeUnless{it is CancellationException}?.let{"转写失败，录音已停止，待处理音频已保留：${it.message}。点击重试；若放弃，请删除缓存。"} ?: if(failure==null)"转写已落盘" else "")
                        }
                        if(visibleSession!=id)files.deleteIfEmpty(id)
                    }finally{worker=null}
                }
            }}}
        }
        worker=job
        job.start()
    }
    fun discard(id:String){launchSessionCommand(id){
        val expected=files.deferredWithdrawalTarget(id)
        withManualCommands(expected){
        try{
            check(active.isBlank() || active==id){"另一会议仍在运行"}
            check(run?.let{chunks.isFenced(it)}!=true){"请等待当前录音结束"}
            check(!recording && capture?.isActive!=true && worker?.isActive!=true){"请先停止并等待转写结束"}
            files.prepareManualDeferredMutation(id,expected)
            if (!files.canUseActiveMeeting(id)) return@withManualCommands
            files.resumeRestoredMeeting(id)
            run?.let{endRun(it)}
            pending(id).forEach{check(it.delete())};files.append(id,"discard-${System.currentTimeMillis()}","\n> 用户放弃了尚未转写的音频缓存。\n");files.update(id,"status" to JsonPrimitive("stopped"));runtime.releaseSpeech();files.project(id);publish(id)
        }catch(e:MeetingDeferredWithdrawalFailure){reportDeferredWithdrawal(id,e)}
        catch(e:Exception){publish(id,e.message?:"无法放弃缓存")}
    }}}
    /** Try the same reservation used by short foreground capture; never wait for a command. */
    internal fun tryReserveIdleRecorder(): AutoCloseable? {
        val owner = Any()
        val closed = AtomicBoolean()
        val lease = AutoCloseable { if (closed.compareAndSet(false, true)) commands.unlock(owner) }
        if (!commands.tryLock(owner)) return null
        if (run != null || recording || mic != null || capture?.isCompleted == false || worker?.isCompleted == false) {
            lease.close()
            return null
        }
        return lease
    }

    /** Reserve the idle microphone for a short foreground capture, without starting a meeting. */
    internal suspend fun withIdleMicrophone(action: suspend () -> Unit): Boolean {
        val lease = tryReserveIdleRecorder() ?: return false
        lease.use { action() }
        return true
    }

    internal suspend fun <T> withArchiveIdle(action: suspend () -> T): T {
        val lease = tryReserveIdleRecorder() ?: throw SessionWriteBarrier.Busy()
        return lease.use { action() }
    }

    suspend fun <T> withIdleSession(id:String,action:suspend()->T):T=commands.withLock{
        check(active!=id || (run?.let{chunks.isFenced(it)}!=true && !recording && worker?.isActive!=true && capture?.isActive!=true)){"请先停止会议录音，并等待转写完成后再删除"}
        action()
    }
    companion object{fun stamp(ms:Long)="%02d:%02d:%02d".format(ms/3600000,ms/60000%60,ms/1000%60)}
}

@Suppress("MissingPermission")
private fun openMeetingMicrophone():MeetingRecorder.Microphone {
    val min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
    check(min>0){"设备不支持16kHz录音"}
    val record=AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,maxOf(min*2,32000))
    try{
        check(record.state==AudioRecord.STATE_INITIALIZED){"无法初始化麦克风"}
        record.startRecording()
        check(record.recordingState==AudioRecord.RECORDSTATE_RECORDING){"麦克风被占用"}
    }catch(t:Throwable){record.release();throw t}
    return object:MeetingRecorder.Microphone {
        override suspend fun read(buffer:ShortArray,offset:Int,length:Int)=record.read(buffer,offset,length)
        override fun stop(){record.stop()}
        override fun release(){record.release()}
    }
}
