package dev.aiharness.core.engine

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Process-wide memory policy. Consent lasts only until the current meeting finishes. */
object LocalInferenceGuard {
    enum class RamTier { BELOW_16, EXACT_16, ABOVE_16 }
    private val lock = ReentrantLock()
    private val confirmationLock = Mutex()
    private val pending = MutableStateFlow<Long?>(null)
    val confirmation = pending.asStateFlow()
    private var answer: CompletableDeferred<Boolean>? = null
    private var sequence = 0L
    private var meetingGeneration = 0L
    private var tier = RamTier.BELOW_16
    private var consent = false
    @Volatile var meetingActive = false; private set
    private var localLeases = 0
    private var maintenance = false
    private var deferredOwner: Any? = null
    /** Set for one meeting when the caller measured enough free memory for speech plus local models. */
    private var memoryChecked = false

    fun configure(advertisedRamGb: Int) = lock.withLock {
        tier = when { advertisedRamGb > 16 -> RamTier.ABOVE_16; advertisedRamGb == 16 -> RamTier.EXACT_16; else -> RamTier.BELOW_16 }
    }
    val concurrentAllowed: Boolean get() = lock.withLock { memoryChecked || tier == RamTier.ABOVE_16 || tier == RamTier.EXACT_16 && consent }
    val policyDescription: String get() = lock.withLock { when(tier) {
        RamTier.ABOVE_16 -> "本机内存大于16GB，可同时运行语音识别和本地聊天模型。"
        RamTier.EXACT_16 -> "本机内存16GB，同时加载可能因 OOM 导致记录中断；首次并行前需确认风险。"
        RamTier.BELOW_16 -> "本机内存小于16GB，不支持同时加载语音识别和本地聊天模型。"
    } }
    private fun checkConcurrent() {
        if (memoryChecked) return
        check(tier != RamTier.BELOW_16) { "本机内存小于16GB，不支持同时加载语音识别和本地模型。请停止录音并等待转写完成，或使用在线聊天模型。" }
        check(tier != RamTier.EXACT_16 || consent) { "16GB设备同时加载可能因 OOM 导致记录中断，请先确认并行运行警告。" }
    }
    private fun checkNoDeferredOwner() {
        check(deferredOwner == null) { "本机延后转写正在运行，请稍后重试" }
    }

    /** Await UI consent before either side starts. acquire/begin recheck atomically after this. */
    suspend fun prepare(local: Boolean) {
        val overlap = lock.withLock {
            checkNoDeferredOwner()
            if (local) meetingActive else localLeases > 0
        }
        if (!overlap) return
        confirmationLock.withLock prompt@{
            // Publish the prompt atomically with the overlap check so an exclusive owner
            // cannot enter between deciding to prompt and recording the pending request.
            val (id, generation, deferred) = lock.withLock {
                checkNoDeferredOwner()
                if (!(if (local) meetingActive else localLeases > 0)) return@prompt
                if (memoryChecked) return@prompt
                check(tier != RamTier.BELOW_16) { "本机内存小于16GB，不支持同时加载语音识别和本地模型。请停止录音并等待转写完成，或使用在线聊天模型。" }
                if (tier != RamTier.EXACT_16 || consent) return@prompt
                val id = ++sequence
                val generation = meetingGeneration
                val deferred = CompletableDeferred<Boolean>()
                answer = deferred
                pending.value = id
                Triple(id, generation, deferred)
            }
            try {
                check(deferred.await()) { "已取消同时加载，会议记录继续保留。" }
                lock.withLock { check(generation==meetingGeneration){"会议已结束，请重新发起本地推理"};consent=true }
            } finally {
                lock.withLock { if(pending.value==id) {pending.value=null;answer=null} }
            }
        }
    }
    fun respond(id:Long, allow:Boolean) = lock.withLock { if(pending.value==id) answer?.complete(allow); Unit }
    fun acquireLocal() = lock.withLock {
        checkNoDeferredOwner()
        check(!maintenance) { "模型正在管理中，请稍后重试" }
        if (meetingActive) checkConcurrent()
        localLeases++
    }
    fun releaseLocal() { lock.withLock { check(localLeases>0); localLeases-- } }
    /** [memoryChecked]: the caller verified free memory for every model it will run at once. */
    fun beginMeeting(memoryChecked: Boolean = false) = lock.withLock {
        checkNoDeferredOwner()
        check(!maintenance){"模型正在管理中，请稍后重试"}
        check(!meetingActive) { "另一会议任务仍在运行" }
        this.memoryChecked = memoryChecked
        try { if(localLeases>0) checkConcurrent() } catch (e: IllegalStateException) { this.memoryChecked = false; throw e }
        meetingActive=true
    }
    fun endMeeting() = lock.withLock { meetingActive=false;consent=false;memoryChecked=false;meetingGeneration++;answer?.complete(false);Unit }
    suspend fun <T> maintainModels(block:suspend ()->T):T {
        lock.withLock {
            checkNoDeferredOwner()
            check(!maintenance && !meetingActive && localLeases == 0) { "请先结束会议或本地推理，再管理模型" }
            maintenance = true
        }
        try{return block()}finally{lock.withLock{maintenance=false}}
    }

    /**
     * Runs [block] exclusively against guarded local inference, speech/meetings and model
     * maintenance. Returns null on contention without waiting for them, prompting or evicting.
     * The lease lasts until [block] exits, including noncancellable work and cleanup. The caller
     * must not detach work that outlives [block]. Exceptions (including cancellation) propagate.
     */
    suspend fun <T : Any> tryWithDeferredExclusive(block: suspend () -> T): T? {
        // Consent callbacks can be resumed inline during state updates. Do not run a
        // caller block reentrantly under the state lock, or wait for another thread's update.
        if (lock.isHeldByCurrentThread || !lock.tryLock()) return null
        val owner = try {
            if (localLeases > 0 || meetingActive || maintenance || answer != null || deferredOwner != null) {
                return null
            }
            Any().also { deferredOwner = it }
        } finally {
            lock.unlock()
        }
        try {
            currentCoroutineContext().ensureActive()
            return block()
        } finally {
            lock.withLock { if (deferredOwner === owner) deferredOwner = null }
        }
    }

    suspend fun <T> withLocal(block:suspend ()->T):T {
        prepare(local=true);acquireLocal()
        try { return block() } finally { releaseLocal() }
    }
}
