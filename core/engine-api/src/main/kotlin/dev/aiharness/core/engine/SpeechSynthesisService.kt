package dev.aiharness.core.engine

/** Speech output is independently configurable from online transcription. */
interface SpeechSynthesisService {
    suspend fun isAvailable():Boolean
    suspend fun synthesize(text:String,voice:String?=null):ByteArray
}

/** Reserved API contract; the first release intentionally has no clone implementation. */
interface VoiceCloneService {
    val available:Boolean
    suspend fun create(referencePcm24k:FloatArray,transcript:String?):VoiceCloneHandle
}
data class VoiceCloneHandle(val id:String,val name:String)
