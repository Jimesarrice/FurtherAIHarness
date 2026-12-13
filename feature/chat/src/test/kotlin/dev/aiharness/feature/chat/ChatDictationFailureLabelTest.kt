package dev.aiharness.feature.chat

import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_STREAMING
import org.junit.Test
import kotlin.test.assertEquals

class ChatDictationFailureLabelTest {
    @Test fun `streaming failure labels identify only the engine that failed to finalize`() {
        assertEquals(R.string.chat_dictation_streaming_only_finalization_failed,
            failureLabel("streaming_only_finalization_decode_limit", LOCAL_STREAMING))
        assertEquals(R.string.chat_dictation_streaming_qwen_finalization_failed,
            failureLabel("finalization_decode_failed", LOCAL_STREAMING))
        assertEquals(R.string.chat_dictation_streaming_failed,
            failureLabel("streaming_vad_failed", LOCAL_STREAMING))
        assertEquals(R.string.chat_dictation_streaming_failed,
            failureLabel("pipeline_failed", LOCAL_STREAMING))
    }

    @Test fun `streaming startup messages identify native runtime or stage failures`() {
        assertEquals(R.string.chat_dictation_streaming_native_unavailable,
            failureLabel("streaming_native_unavailable", LOCAL_STREAMING))
        assertEquals(R.string.chat_dictation_streaming_zipformer_init_failed,
            failureLabel("streaming_zipformer_init_failed", LOCAL_STREAMING))
        assertEquals(R.string.chat_dictation_streaming_silero_init_failed,
            failureLabel("streaming_silero_init_failed", LOCAL_STREAMING))
    }

    @Test fun `specific assets and busy messages take priority over the finalization fallback`() {
        assertEquals(R.string.chat_dictation_streaming_qwen_assets,
            failureLabel("finalization_assets_not_ready", LOCAL_STREAMING))
        assertEquals(DictationModelDownload.QWEN_ASR, dictationModelDownload("finalization_assets_not_ready"))
        assertEquals(DictationModelDownload.STREAMING, dictationModelDownload("streaming_assets_not_ready"))
        assertEquals(R.string.chat_dictation_qwen_inference_busy,
            failureLabel("finalization_local_inference_busy", LOCAL_STREAMING))
    }
}
