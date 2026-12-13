package dev.aiharness.feature.workspace

import dev.aiharness.core.engine.OnlineAudioService

class FakeOnlineAudio(
    private val available: Boolean = true,
    private val transcript: String = "转写结果",
    private val speech: ByteArray = byteArrayOf(1, 2, 3),
    private val fail: Boolean = false,
) : OnlineAudioService {
    var lastText: String? = null

    override suspend fun isAvailable(): Boolean = available

    override suspend fun transcribe(audio: ByteArray, fileName: String, mimeType: String): String {
        if (fail) throw IllegalStateException("asr failed")
        return transcript
    }

    override suspend fun synthesize(text: String, voice: String?): ByteArray {
        lastText = text
        if (fail) throw IllegalStateException("tts failed")
        return speech
    }
}
