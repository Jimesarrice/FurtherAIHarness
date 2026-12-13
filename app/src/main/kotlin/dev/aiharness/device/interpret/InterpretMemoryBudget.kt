package dev.aiharness.device.interpret

import android.app.ActivityManager
import android.content.Context
import dev.aiharness.ui.interpret.InterpretMemoryPlan
import dev.aiharness.feature.interpret.InterpretationPair
import dev.aiharness.feature.interpret.Phase
import dev.aiharness.core.engine.SpeechInputRoute

/**
 * Memory each local model needs during simultaneous interpretation, measured with the debug
 * InterpretBenchActivity on an Android 16 device with 16 GB RAM (2026-12-01): per model, the
 * larger of its peak process RSS growth and the drop in system available memory while it worked,
 * rounded up. Measured (RSS / available): ASR +325 / -399 MB, 2B +1091 / -1682 MB,
 * TTS +1758 / -1363 MB. All three running together: +2511 / -3938 MB at the worst moment.
 */
internal object InterpretMemoryBudget {
    /** Zipformer bilingual streaming recognizer + Silero VAD. */
    const val ASR_MB = 400L
    /** Qwen3.5-2B Q4_K_M translation with a 4096-token context (weights, KV cache, NPU buffers). */
    const val TRANSLATION_MB = 1_700L
    /** Qwen3-TTS 0.6B CustomVoice while synthesizing a sentence. */
    const val TTS_MB = 1_800L
    /** Headroom so the system does not start killing the app at the exact limit. */
    const val MARGIN_MB = 500L

    /** Conservative estimate until SenseVoice + Silero is measured on-device. */
    const val SENSEVOICE_ASR_MB = 600L

    fun plan(availableMb: Long, pair: InterpretationPair = InterpretationPair.ZH_EN): InterpretMemoryPlan {
        val need = recognizerMb(pair) + TRANSLATION_MB + MARGIN_MB
        return InterpretMemoryPlan(availableMb, translate = availableMb >= need, translateNeedMb = need)
    }

    private fun recognizerMb(pair: InterpretationPair) =
        if (pair.recognition == SpeechInputRoute.LOCAL_SENSEVOICE) SENSEVOICE_ASR_MB else ASR_MB

    /** Live memory reflects resident ASR; on a resumed run it may not be warm yet. */
    fun canSpeak(availableMb: Long, phase: Phase, translationEnabled: Boolean,
        warmingRecognizer: InterpretationPair? = null): Boolean {
        val translation = if (phase == Phase.LISTENING && translationEnabled) TRANSLATION_MB else 0L
        val recognizer = warmingRecognizer?.let(::recognizerMb) ?: 0L
        return availableMb >= TTS_MB + translation + recognizer + MARGIN_MB
    }

    fun measure(context: Context, pair: InterpretationPair = InterpretationPair.ZH_EN) = plan(availableMb(context), pair)

    fun availableMb(context: Context): Long {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info) ?: return 0L
        return info.availMem / (1024L * 1024L)
    }
}
