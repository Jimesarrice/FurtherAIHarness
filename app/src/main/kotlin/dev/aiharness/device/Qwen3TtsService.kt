package dev.aiharness.device

import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.engine.Qwen3TtsVoices
import dev.aiharness.core.engine.Qwen3TtsVoice
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.LocalTtsActivity
import dev.aiharness.core.engine.SpeechSynthesisService
import dev.aiharness.core.engine.VoiceCloneService
import dev.aiharness.core.engine.VoiceCloneHandle
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resumeWithException

internal object Qwen3TtsNative {
    private val loaded by lazy { System.loadLibrary("aih_qwen3_tts");true }
    fun ensureLoaded(){check(loaded)}
    external fun reset()
    external fun cancel()
    external fun synthesize(directory:ByteArray,text:ByteArray,language:Int,threads:Int,speakerId:Int = -1):ByteArray?
}

@Singleton
class Qwen3TtsService @Inject constructor(private val assets:SpeechAssets,private val localModels:AppLocalChatModelSource){
    private val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val mutex=Mutex()
    val ready:Boolean get()=assets.ttsReady()
    fun readyFor(voiceId:String)=assets.ttsReady(dev.aiharness.core.engine.Qwen3TtsVoices.resolve(voiceId).customVoice)
    /**
     * [concurrent]: the caller measured enough free memory to keep the local chat model loaded
     * (simultaneous interpretation). Then speech neither unloads it nor waits for its exclusive lock.
     */
    suspend fun synthesize(
        text: String,
        voiceId: String = "base",
        concurrent: Boolean = false,
        languageTag: String? = null,
        beforeModelLoad: () -> Unit = {},
    ): ByteArray = suspendCancellableCoroutine { continuation ->
        val voice = Qwen3TtsVoices.resolve(voiceId)
        // Keep both the native mutex and the inference lease until JNI cancellation returns.
        worker.launch {
            LocalTtsActivity.duringSynthesis {
                mutex.withLock {
                    if (!continuation.isActive) return@withLock
                    val cancellationLock = Any()
                    var ownsNative = false
                    try {
                        check(readyFor(voice.id)) { "请先在「设置 → 模型下载」安装所选音色的 Qwen3-TTS 模型" }
                        val nativeJob = currentCoroutineContext()[Job]!!
                        continuation.invokeOnCancellation {
                            synchronized(cancellationLock) { if (ownsNative) Qwen3TtsNative.cancel() }
                            nativeJob.cancel()
                        }
                        val result = exclusiveUnless(concurrent) {
                            ensureActive()
                            if (!concurrent) localModels.unloadForMeeting()
                            LocalInferenceGuard.withLocal {
                                ensureActive()
                                Qwen3TtsNative.ensureLoaded()
                                synchronized(cancellationLock) {
                                    ensureActive()
                                    Qwen3TtsNative.reset()
                                    ownsNative = true
                                }
                                try { synthesizeWav(text, voice, languageTag, beforeModelLoad) }
                                finally { synchronized(cancellationLock) { ownsNative = false } }
                            }
                        }
                        continuation.resume(result) { _, dropped, _ -> dropped.fill(0) }
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            }
        }
    }

    private suspend fun synthesizeWav(
        text: String,
        voice: Qwen3TtsVoice,
        languageTag: String?,
        beforeModelLoad: () -> Unit,
    ): ByteArray {
        val pcm = ByteArrayOutputStream()
        val plain = dev.aiharness.core.markdown.markdownPlainText(text)
        val parts = plain.split(Regex("(?<=[。！？.!?\n])")).filter { it.isNotBlank() }.flatMap { it.chunked(160) }
        check(parts.isNotEmpty()) { "没有可朗读的文本" }
        val directory = assets.ttsDirectory(voice.customVoice).absolutePath.toByteArray(Charsets.UTF_8)
        val context = currentCoroutineContext()
        for (part in parts) {
            context.ensureActive()
            val language = Qwen3TtsVoices.languageFor(part, voice.id, languageTag)
            beforeModelLoad()
            val audio = Qwen3TtsNative.synthesize(directory, part.toByteArray(Charsets.UTF_8), language, 4, voice.speakerId)
            try {
                context.ensureActive()
                check(audio != null && audio.size > 44) { "Qwen3-TTS 未生成音频" }
                pcm.write(audio, 44, audio.size - 44)
            } finally { audio?.fill(0) }
        }
        val data = pcm.toByteArray()
        return ByteBuffer.allocate(44 + data.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + data.size); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(24000); putInt(48000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(data.size); put(data)
        }.array()
    }
}

private suspend fun <T> exclusiveUnless(concurrent:Boolean,block:suspend()->T):T =
    if(concurrent)block() else dev.aiharness.core.engine.LocalModelWork.mutex.withLock{block()}

@Singleton
class AppSpeechSynthesisService @Inject constructor(
    private val settings: SettingsStore,
    private val local: Qwen3TtsService,
    private val online: AppOnlineAudioService,
    private val providers: ProviderRepository,
    private val assets: SpeechAssets,
) : SpeechSynthesisService {
    internal sealed interface Status {
        data class Local(val voiceLabel: String, val fallback: Boolean) : Status
        data class Online(val providerName: String) : Status
        data object Unavailable : Status
    }

    internal fun observeStatus(): Flow<Status> = combine(
        settings.settings,
        providers.observeProviders(),
        providers.observeEnabledModels(),
        assets.running,
    ) { state, configured, _, _ ->
        when (val selected = route(state, providers = configured)) {
            is Route.Local -> Status.Local(Qwen3TtsVoices.resolve(selected.voice).label, selected.fallback)
            is Route.Online -> Status.Online(selected.target.provider.name)
            null -> Status.Unavailable
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    internal sealed interface Route {
        data class Local(val voice: String, val fallback: Boolean) : Route
        data class Online(val target: AppOnlineAudioService.SynthesisTarget) : Route
    }

    internal suspend fun route(
        state: AppSettings,
        voice: String = state.qwenTtsVoice,
        providers: List<dev.aiharness.core.data.db.ProviderEntity>? = null,
    ): Route? = selectSpeechSynthesisRoute(state, voice, local::readyFor) {
        online.synthesisTarget(state, providers)
    }

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) { route(settings.settings.first()) != null }

    override suspend fun synthesize(text: String, voice: String?): ByteArray {
        val state = settings.settings.first()
        val selected = voice?.takeIf { candidate -> state.ttsBackend == "qwen3-local" &&
            dev.aiharness.core.engine.Qwen3TtsVoices.all.any { it.id == candidate }
        } ?: state.qwenTtsVoice
        return when (val target = withContext(Dispatchers.IO) { route(state, selected) }) {
            is Route.Local -> local.synthesize(text, target.voice)
            is Route.Online -> online.synthesize(target.target, state, text, voice)
            null -> error("未找到可用的配音配置。端侧配音请在「模型下载」安装 Qwen3-TTS；在线配音请在「语音与会议」配置供应商，并在「隐私」选择在线朗读。")
        }
    }
}

internal suspend fun selectSpeechSynthesisRoute(
    state: AppSettings,
    voice: String,
    localReady: (String) -> Boolean,
    onlineTarget: suspend () -> AppOnlineAudioService.SynthesisTarget?,
): AppSpeechSynthesisService.Route? = when {
    state.ttsBackend == "qwen3-local" ->
        AppSpeechSynthesisService.Route.Local(voice, fallback = false).takeIf { localReady(voice) }
    state.ttsBackend == "online" && state.ttsBackendExplicit ->
        onlineTarget()?.let { AppSpeechSynthesisService.Route.Online(it) }
    state.ttsBackend == "online" ->
        AppSpeechSynthesisService.Route.Local(voice, fallback = true).takeIf { localReady(voice) }
    else -> null
}

@Singleton
class ReservedVoiceCloneService @Inject constructor():VoiceCloneService {
    override val available=false
    override suspend fun create(referencePcm24k:FloatArray,transcript:String?):VoiceCloneHandle=error("声音克隆接口已预留，当前版本尚未开放")
}
