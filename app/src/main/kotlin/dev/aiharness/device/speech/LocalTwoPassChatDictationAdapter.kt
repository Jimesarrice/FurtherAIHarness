package dev.aiharness.device.speech

import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.device.speech.LocalTwoPassSpeechCapture.Event
import dev.aiharness.feature.chat.ChatStreamingDictationSource
import dev.aiharness.feature.chat.ChatStreamingDictationSource.Event as ChatEvent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** SP12 retains microphone ownership and structured cleanup; page checks run on Main. */
internal fun LocalTwoPassSpeechCapture.asChatStreamingDictationSource(
    main: CoroutineDispatcher = Dispatchers.Main.immediate,
) = ChatStreamingDictationSource { isCurrentPage ->
    val capture = start { withContext(main) { isCurrentPage() } }
    object : ChatStreamingDictationSource.Capture {
        override val events = capture.events.map { event ->
            when (event) {
                is Event.SessionDraft -> ChatEvent.SessionDraft(event.draft.text)
                is Event.Completed -> ChatEvent.Completed(
                    event.streamingFinal?.let { listOf(SpeechInputEvent.Final(0, it, SpeechInputRoute.LOCAL_STREAMING)) }
                        ?: event.sentences.map { SpeechInputEvent.Final(it.sentenceIndex, it.text, it.route) },
                )
                is Event.Failed -> ChatEvent.Failed(event.code)
            }
        }

        override val recordingStarted: kotlinx.coroutines.Deferred<Unit>? get() = capture.recordingStarted

        override suspend fun stop() = capture.stop()
        override suspend fun cancel() = capture.cancel()
    }
}
