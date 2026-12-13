package dev.aiharness.device.speech

import dev.aiharness.device.StreamingAssetsUnavailable
import dev.aiharness.device.VerifiedTwoPassModels
import dev.aiharness.feature.chat.ChatStreamingDictationSource.Event
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class VerifiedChatStreamingDictationTest {
    @Test fun `checking is cold and missing prerequisites never construct capture`() = runTest {
        var permission = false
        var checks = 0
        var status = StreamingAssetsUnavailable.NOT_READY
        val source = verifiedChatStreamingDictationSource({ permission }, { checks++; status }) { error("No capture") }
        val initial = source.start { true }
        assertEquals(0, checks)
        assertEquals(listOf(Event.Failed("record_audio_permission_missing")), initial.events.toList())
        assertEquals(0, checks)
        permission = true
        assertEquals(listOf(Event.Failed("streaming_assets_not_ready")), source.start { true }.events.toList())
        status = StreamingAssetsUnavailable.BUSY
        assertEquals(listOf(Event.Failed("streaming_assets_busy")), source.start { true }.events.toList())
        status = StreamingAssetsUnavailable.QWEN_NOT_READY
        assertEquals(listOf(Event.Failed("finalization_assets_not_ready")), source.start { true }.events.toList())
        assertEquals(3, checks)
    }

    @Test fun `page switch permission revocation stop and cancellation during verification cannot open mic`() = runTest {
        for (change in listOf("leave", "permission", "stop", "cancel")) {
            var current = true
            var permission = true
            var released = false
            val launched = CompletableDeferred<Unit>()
            val checked = CompletableDeferred<Unit>()
            val source = verifiedChatStreamingDictationSource({ permission }, { use ->
                try {
                    launched.complete(Unit)
                    checked.await()
                    use(models())
                    null
                } finally { released = true }
            }) { error("Changed $change: must not construct capture") }
            val capture = source.start { current }
            val events = async { capture.events.toList() }
            launched.await()
            when (change) {
                "leave" -> current = false // Nav entry changes even before composition destroys the old page.
                "permission" -> permission = false
                "stop" -> capture.stop()
                "cancel" -> events.cancelAndJoin()
            }
            checked.complete(Unit)
            if (change != "cancel") assertEquals(when (change) {
                "permission" -> listOf(Event.Failed("record_audio_permission_missing"))
                "stop" -> listOf(Event.Completed(emptyList()))
                else -> emptyList()
            }, events.await())
            assertTrue(released)
        }
    }

    @Test fun `SP12 checks current page again after the fake pipeline prepares`() = runTest {
        val prepared = CompletableDeferred<Unit>()
        val continueToMic = CompletableDeferred<Unit>()
        var current = true
        var opens = 0
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = verifiedChatStreamingDictationSource({ true }, { use -> use(models()); null }) {
            LocalTwoPassSpeechCapture(
                platform = object : Qwen3AsrPcmPlatform {
                    override fun hasRecordAudioPermission() = true
                    override fun open(): Qwen3AsrPcmPlatform.Recorder { opens++; error("Unexpected open") }
                },
                captureAllowed = { true }, verifiedAssetsReady = { true },
                withIdleMicrophone = { error("Must not reserve on stale page") },
                runPipeline = { next, _, input ->
                    prepared.complete(Unit)
                    continueToMic.await()
                    input.start()
                    next()
                    error("Must fail before PCM")
                },
                worker = dispatcher,
            ).asChatStreamingDictationSource(dispatcher)
        }
        val capture = source.start { current }
        val running = async { capture.events.toList() }
        prepared.await()
        current = false
        continueToMic.complete(Unit)
        runCurrent()
        assertEquals(listOf(Event.Failed("capture_not_allowed")), running.await())
        assertEquals(0, opens)
    }

    private fun models() = VerifiedTwoPassModels(
        ZipformerStreamingDecoder.LocalModelFiles(File("encoder"), File("decoder"), File("joiner"), File("tokens")),
        File("vad"), checkNotNull(Qwen3AsrModelFiles.resolve { File("fake", it) }),
    )
}
