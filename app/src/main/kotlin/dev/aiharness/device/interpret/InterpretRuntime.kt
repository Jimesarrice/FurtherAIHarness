package dev.aiharness.device.interpret

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.OnlineAudioService
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.device.AppLocalChatModelSource
import dev.aiharness.device.MeetingRecorder
import dev.aiharness.device.Qwen3TtsService
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.speech.InterpretPcmSource
import dev.aiharness.device.speech.InterpretStreamingInput
import dev.aiharness.device.speech.interpretCloudUtterances
import dev.aiharness.feature.chat.LocalChatModelSource
import dev.aiharness.feature.chat.generateTranslationText
import dev.aiharness.feature.chat.withLocalTranslationEngine
import dev.aiharness.feature.interpret.CloudRoute
import dev.aiharness.feature.interpret.InterpretSession
import dev.aiharness.feature.interpret.InterpretationPair
import dev.aiharness.feature.interpret.InterpretLanguage
import dev.aiharness.feature.interpret.Phase
import dev.aiharness.feature.interpret.Subtitle
import dev.aiharness.ui.interpret.CaptionSpeechProblem
import dev.aiharness.ui.interpret.CaptionSpeechException
import dev.aiharness.feature.interpret.RecordSink
import dev.aiharness.feature.interpret.SegmentedTranslateTransport
import dev.aiharness.feature.interpret.SpeechPcm
import dev.aiharness.feature.interpret.TranslationRequest
import dev.aiharness.feature.interpret.Translator
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first

/** Entry for the next-batch host. Build one handle per logical session, refresh before each user start. */
internal class InterpretRuntime @Inject constructor(
    @ApplicationContext private val context: Context,
    private val models: AppLocalChatModelSource,
    private val settings: SettingsStore,
    private val assets: SpeechAssets,
    private val meeting: MeetingRecorder,
    private val workspace: RoomWorkspaceStore,
    private val tts: Qwen3TtsService,
) {
    fun newSession(owner: CoroutineScope, limitMs: Long, pair: InterpretationPair): InterpretSession =
        InterpretSession(owner, input(pair = pair), translator(), RecordSink { record ->
            val unique = UUID.randomUUID().toString()
            workspace.createRecordingDoc("同声传译 ${record.titleTime} $unique", record.markdown()).id
        }, limitMs = limitMs, pair = pair)

    /** [pcm] replaces the microphone for the debug bench. */
    fun input(pcm: InterpretPcmSource? = null,
        pair: InterpretationPair = InterpretationPair.ZH_EN): (() -> Boolean, Boolean) -> SpeechInputEngine = { isCurrent, memoryChecked ->
        InterpretStreamingInput(context, assets, meeting, models, isCurrent, pcm, memoryChecked,
            route = checkNotNull(pair.recognition), pairLabel = "${pair.first.tag}-${pair.second.tag}")
    }

    suspend fun senseVoiceReady() = assets.senseVoiceReady(withVad = true)

    /** One sentence at a time with a small fixed context; the chat context setting is irrelevant here. */
    fun translator(): Translator = localInterpretTranslator(models) { INTERPRET_CONTEXT }

    /** Explicit playback never uses a cloud route or waits for the translation engine's lock. */
    suspend fun synthesizeCaption(line: Subtitle, phase: Phase, translationEnabled: Boolean,
        warmingRecognizer: InterpretationPair? = null): SpeechPcm {
        val voice = withContext(Dispatchers.IO) { voiceFor(line.direction.target) }
            ?: throw CaptionSpeechException(CaptionSpeechProblem.MODEL_MISSING)
        val wav = tts.synthesize(checkNotNull(line.translated), voice, concurrent = true, languageTag = line.direction.target.tag) {
            if (!InterpretMemoryBudget.canSpeak(InterpretMemoryBudget.availableMb(context), phase, translationEnabled, warmingRecognizer)) {
                throw CaptionSpeechException(CaptionSpeechProblem.LOW_MEMORY)
            }
        }
        return decodeQwenPcm(wav) ?: throw CaptionSpeechException(CaptionSpeechProblem.FAILED)
    }

    private suspend fun voiceFor(language: InterpretLanguage): String? {
        val preferred = settings.settings.first().qwenTtsVoice
        val nativeVoices = when (language) {
            InterpretLanguage.ZH -> listOf("vivian", "serena", "uncle_fu", "dylan", "eric")
            InterpretLanguage.EN -> listOf("aiden", "ryan")
            InterpretLanguage.JA -> listOf("ono_anna")
            InterpretLanguage.RU -> emptyList() // Multilingual model, but no Russian-native preset.
        }
        val candidates = if (language == InterpretLanguage.RU) listOf(preferred, "vivian")
            else listOfNotNull(preferred.takeIf { it in nativeVoices }) + nativeVoices
        return (candidates + "base").firstOrNull { tts.readyFor(it) }
    }

    /** The host resolves the selected model and exact HTTPS recipients before displaying consent. */
    fun segmentedCloudRoute(disclosedRecipients: String, pair: InterpretationPair, pinnedAsr: OnlineAudioService,
        pinnedChat: Translator): CloudRoute = CloudRoute(
        disclosedRecipients, pair.defaultDirection, SegmentedTranslateTransport(pinnedAsr, pinnedChat, pair),
        interpretCloudUtterances(context, assets, meeting, models),
    )
}

private const val INTERPRET_CONTEXT = 4096

internal fun localInterpretTranslator(models: LocalChatModelSource, limit: suspend () -> Int): Translator = Translator { request ->
    val model = models.observeModels().first().firstOrNull { it.fileName.equals("Qwen3.5-2B-Q4_K_M.gguf", ignoreCase = true) }
        ?: return@Translator null
    val context = limit()
    // Live captions and manual edits share LocalModelWork.mutex via this lease, through
    // native stream completion (including cancellation cleanup) and engine release.
    models.withLocalTranslationEngine(model, context) { engine ->
        generateTranslationText(engine, model.fileName, listOf(
            ChatMessage(Role.SYSTEM, TranslationRequest.INSTRUCTION), ChatMessage(Role.USER, request.prompt()),
        ), context, maxTokens = 768)
    }
}

/** Qwen3TtsService's fixed mono PCM16 WAV; reject every other shape. Consumes the byte array. */
internal fun decodeQwenPcm(wav: ByteArray): SpeechPcm? {
    try {
        if (wav.size <= 44 || (wav.size - 44) % 2 != 0) return null
        val data = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        fun marker(offset: Int, text: String) = text.indices.all { wav[offset + it] == text[it].code.toByte() }
        if (!marker(0, "RIFF") || data.getInt(4) != wav.size - 8 || !marker(8, "WAVE") || !marker(12, "fmt ") ||
            data.getInt(16) != 16 || data.getShort(20).toInt() != 1 || data.getShort(22).toInt() != 1 ||
            data.getInt(24) != 24_000 || data.getShort(34).toInt() != 16 || !marker(36, "data") ||
            data.getInt(40) != wav.size - 44) return null
        return SpeechPcm(24_000, ShortArray((wav.size - 44) / 2) { data.getShort(44 + 2 * it) })
    } finally { wav.fill(0) }
}
