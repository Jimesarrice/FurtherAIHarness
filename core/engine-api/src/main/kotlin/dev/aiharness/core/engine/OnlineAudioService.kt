package dev.aiharness.core.engine

/**
 * 在线语音能力（ASR/TTS）：由 App 层用已配置的 OpenAI 兼容供应商实现。
 * 本地语音引擎不在本批范围；不可用时调用方必须给出明确提示。
 */
interface OnlineAudioService : SpeechSynthesisService {
    override suspend fun isAvailable(): Boolean

    /** 音频文件 → 文本；失败抛异常（由 UI 转成可读错误）。 */
    suspend fun transcribe(audio: ByteArray, fileName: String, mimeType: String): String

    /** 文本 → MP3 字节；voice 为空时用设置里的默认音色。 */
    override suspend fun synthesize(text: String, voice: String?): ByteArray
}