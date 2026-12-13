package dev.aiharness.device

import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundRecipient
import dev.aiharness.core.engine.fingerprint
import dev.aiharness.core.engine.OnlineAudioService
import dev.aiharness.engine.cloud.DeepSeekSupport
import dev.aiharness.engine.cloud.OnlineAudioApi
import java.net.URI
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

internal fun AppSettings.allowsMeetingAudio() = meetingCloudAudioEnabled && localContentPrivacyReadable &&
    localContentPrivacy != dev.aiharness.core.data.settings.LocalContentPrivacy.LOCAL_ONLY

/**
 * 在线语音：使用设置指定的 OpenAI 兼容供应商，或自动选择第一个有 Key 的供应商。
 * DeepSeek 若没有语音端点，会在调用时返回可读 HTTP 错误；不回退到本地引擎。
 */
@Singleton
class AppOnlineAudioService @Inject constructor(
    private val providers: ProviderRepository,
    private val settingsStore: SettingsStore,
    private val api: OnlineAudioApi,
) : OnlineAudioService {

    override suspend fun isAvailable(): Boolean = resolve() != null

    override suspend fun transcribe(audio: ByteArray, fileName: String, mimeType: String): String {
        val (provider, key) = target()
        val settings = settingsStore.settings.first()
        check(settings.localContentPrivacyReadable && settings.localContentPrivacy != dev.aiharness.core.data.settings.LocalContentPrivacy.LOCAL_ONLY) {
            "当前隐私设置不允许发送录音，请使用端侧转写。"
        }
        OutboundPrivacy.check(OutboundRecipient.endpoint("ASR", provider.baseUrl, provider.id, key),
            fingerprint(fileName, mimeType, audio.size.toString()), setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING))
        val text = if (DeepSeekSupport.isDeepSeek(provider.baseUrl)) {
            api.deepSeekTranscribe(provider.baseUrl, key, audio, fileName, mimeType)
        } else {
            api.transcribe(
                baseUrl = provider.baseUrl,
                apiKey = key,
                model = settings.asrModel,
                audio = audio,
                fileName = fileName,
                mimeType = mimeType,
            )
        }
        android.util.Log.i(
            "AIH-AUDIO",
            "asr provider=${provider.name} deepseek=${DeepSeekSupport.isDeepSeek(provider.baseUrl)} " +
                "bytes=${audio.size} text=${text.length}",
        )
        return text
    }

    override suspend fun synthesize(text: String, voice: String?): ByteArray {
        val settings = settingsStore.settings.first()
        val target = synthesisTarget(settings) ?: error("未配置支持语音合成的在线供应商")
        return synthesize(target, settings, text, voice)
    }

    internal class SynthesisTarget(val provider: ProviderEntity, val source: String, val key: String)

    internal suspend fun synthesize(target: SynthesisTarget, settings: AppSettings, text: String, voice: String?): ByteArray {
        val provider = target.provider
        val key = target.key
        OutboundPrivacy.check(OutboundRecipient.endpoint("TTS", provider.baseUrl, provider.id, key), fingerprint(text))
        val bytes = if (DeepSeekSupport.isDeepSeek(provider.baseUrl)) {
            api.deepSeekSynthesize(
                baseUrl = provider.baseUrl,
                apiKey = key,
                voice = voice?.takeIf { it.isNotBlank() } ?: settings.ttsVoice,
                text = text,
            )
        } else {
            api.synthesize(
                baseUrl = provider.baseUrl,
                apiKey = key,
                model = settings.ttsModel,
                voice = voice?.takeIf { it.isNotBlank() } ?: settings.ttsVoice,
                text = text,
            )
        }
        android.util.Log.i(
            "AIH-AUDIO",
            "tts provider=${provider.name} deepseek=${DeepSeekSupport.isDeepSeek(provider.baseUrl)} " +
                "chars=${text.length} bytes=${bytes.size}",
        )
        return bytes
    }

    private suspend fun target(): Pair<ProviderEntity, String> =
        resolve() ?: error("未配置在线语音供应商：请在设置中选择一个支持 /audio 的 OpenAI 兼容供应商并填写 Key")

    internal suspend fun synthesisTarget(
        settings: AppSettings,
        configured: List<ProviderEntity>? = null,
    ): SynthesisTarget? {
        val all = configured ?: providers.observeProviders().first()
        if (settings.audioProviderId.isNotBlank()) {
            val provider = all.firstOrNull { it.id == settings.audioProviderId } ?: return null
            val key = providers.apiKeyFor(provider)?.takeIf(String::isNotBlank) ?: return null
            return SynthesisTarget(provider, "manual", key)
        }
        fun officialHost(provider: ProviderEntity): String? {
            val address = runCatching { URI(provider.baseUrl) }.getOrNull() ?: return null
            return address.host?.lowercase(Locale.ROOT)?.takeIf {
                address.scheme == "https" && address.rawUserInfo == null && address.rawQuery == null &&
                    address.rawFragment == null
            }
        }
        val candidates = all.mapNotNull { provider -> officialHost(provider)?.let { provider to it } }
            .sortedBy { (_, host) -> when (host) { "api.deepseek.com" -> 0; "api.openai.com" -> 1; else -> 2 } }
        for ((provider, host) in candidates) {
            val key = providers.apiKeyFor(provider)?.takeIf(String::isNotBlank) ?: continue
            val source = when {
                host == "api.deepseek.com" -> "official"
                provider.apiType !in ProviderRepository.OPENAI_API_TYPES -> continue
                host == "api.openai.com" -> "official"
                providers.observeModels(provider.id).first().any { it.enabled && it.modelId == settings.ttsModel } ->
                    "configured_model"
                else -> continue
            }
            return SynthesisTarget(provider, source, key)
        }
        return null
    }

    private suspend fun resolve(): Pair<ProviderEntity, String>? =
        resolve(settingsStore.settings.first(), providers.observeProviders().first())

    private suspend fun resolve(settings: AppSettings, all: List<ProviderEntity>): Pair<ProviderEntity, String>? {
        val preferred = settings.audioProviderId.takeIf { it.isNotBlank() }
            ?.let { id -> all.firstOrNull { it.id == id } }
        if(settings.audioProviderId.isNotBlank() && preferred==null)return null
        val candidates = if (preferred != null) listOf(preferred) else all.filter {
            val host=runCatching{java.net.URI(it.baseUrl).host}.getOrNull()
            host=="api.deepseek.com" || host=="api.openai.com"
        }.sortedBy { if (DeepSeekSupport.isDeepSeek(it.baseUrl)) 0 else 1 }
        for (provider in candidates) {
            val key = providers.apiKeyFor(provider)?.takeIf { it.isNotBlank() } ?: continue
            return provider to key
        }
        return null
    }
}