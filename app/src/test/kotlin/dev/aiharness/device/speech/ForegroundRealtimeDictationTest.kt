package dev.aiharness.device.speech

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.aiharness.core.data.settings.RealtimeDictationLimits
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD_REALTIME
import dev.aiharness.device.LiveDictationSocket
import dev.aiharness.feature.chat.ChatRealtimeDictationSource.Preparation
import dev.aiharness.feature.chat.ChatRealtimeDictationSource.Update
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundRealtimeDictationTest {
    @Test fun requiresBothConsentsAndReportsMissingKeyWithoutIo() = runTest {
        val f = Fixture { testScheduler.currentTime }
        assertEquals(Preparation.Unavailable("realtime_billing_required"), f.begin().prepare())
        f.configure()
        f.keyAvailable = false
        assertEquals(Preparation.Unavailable("realtime_key_missing"), f.begin().prepare())
        f.keyAvailable = true
        val attempt = f.begin()
        val consent = assertIs<Preparation.Consent>(attempt.prepare())
        assertTrue(consent.origin.startsWith("wss://"))
        assertNull(attempt.confirm(Preparation.Consent(consent.origin, consent.model)))
        attempt.revoke()
        assertNull(attempt.confirm(consent))
        assertEquals(0, f.connects)
        assertEquals(0, f.starts)
        assertEquals(0L, f.store.readRealtimeDictation().usedMs)
    }

    @Test fun exactTenMinuteCapKeepsFinalAndThirtyMinutesBlocksUntilReset() = runTest {
        val f = Fixture { testScheduler.currentTime }
        f.configure()
        repeat(3) { index ->
            val a = f.begin()
            val consent = assertIs<Preparation.Consent>(a.prepare())
            val flow = assertNotNull(a.confirm(consent))
            assertNull(a.confirm(consent))
            val updates = mutableListOf<Update>()
            val job = launch { flow.collect { updates += it } }
            runCurrent()
            assertEquals(index, f.starts) // Upgrade and session.created alone are insufficient.
            f.server(updated)
            advanceTimeBy(30); runCurrent()
            assertEquals(index + 1, f.starts)
            assertTrue(f.sent.any { it.contains("input_audio_buffer.append") && it.contains("NBI=") })
            f.server(commit); f.server(final)
            advanceTimeBy(599_969); runCurrent()
            assertTrue(job.isActive)
            advanceTimeBy(1); runCurrent(); job.join()
            assertEquals(Update.Elapsed(600_000), updates.filterIsInstance<Update.Elapsed>().last())
            assertEquals(listOf(SpeechInputEvent.Final(0, "fixture final", CLOUD_REALTIME)),
                updates.filterIsInstance<Update.Speech>().map { it.event }.filterIsInstance<SpeechInputEvent.Final>())
            assertEquals(Update.Speech(SpeechInputEvent.Failed("realtime_time_limit")), updates.last())
            assertEquals(index + 1, f.closes)
            assertEquals(index + 1, f.cancels)
            assertEquals((index + 1) * 600_000L, f.store.readRealtimeDictation().usedMs)
        }
        assertEquals(Preparation.Unavailable("realtime_total_limit"), f.begin().prepare())
        assertEquals(3, f.connects)
        f.store.resetRealtimeUsage()
        assertEquals(0L, f.store.readRealtimeDictation().usedMs)
        assertIs<Preparation.Consent>(f.begin().prepare())
    }

    @Test fun revokeClosesImmediatelyAndRefundsUnusedTime() = runTest {
        val f = Fixture(RealtimeDictationLimits(300, 900)) { testScheduler.currentTime }
        f.configure()
        val a = f.begin()
        val job = launch { assertNotNull(a.confirm(assertIs(a.prepare()))).collect {} }
        runCurrent(); f.server(updated); advanceTimeBy(45); runCurrent()
        assertEquals(1, f.starts)
        val count = f.sent.size
        a.revoke()
        assertEquals(1, f.closes)
        assertEquals(1, f.cancels)
        f.server(commit); f.server(final)
        advanceTimeBy(30); runCurrent(); job.join()
        assertEquals(count, f.sent.size)
        assertEquals(45L, f.store.readRealtimeDictation().usedMs)
    }

    @Test fun admissionDenialAndInFlightInterruptionNeverSendMoreAudio() = runTest {
        val f = Fixture(RealtimeDictationLimits(300, 900)) { testScheduler.currentTime }
        f.configure()
        suspend fun updatesFor(denied: Boolean, call: Boolean): List<Update> {
            f.permission = !denied
            f.call = false
            val a = f.begin()
            val flow = assertNotNull(a.confirm(assertIs(a.prepare())))
            val updates = mutableListOf<Update>()
            val job = launch { flow.collect { updates += it } }
            runCurrent()
            if (call) {
                f.server(updated); advanceTimeBy(30); runCurrent()
                f.call = true
                f.sent.clear()
                advanceTimeBy(15); runCurrent()
                assertTrue(f.sent.isEmpty())
            }
            job.join()
            return updates
        }
        assertEquals(Update.Speech(SpeechInputEvent.Failed("record_audio_permission_denied")), updatesFor(true, false).last())
        assertEquals(0, f.connects)
        assertEquals(Update.Speech(SpeechInputEvent.Failed("realtime_interrupted")), updatesFor(false, true).last())
        assertEquals(1, f.closes)
        assertEquals(1, f.cancels)
    }

    @Test fun socketLossAndProviderErrorKeepAcceptedFinalAndReleaseBeforeReporting() = runTest {
        val f = Fixture(RealtimeDictationLimits(300, 900)) { testScheduler.currentTime }
        f.configure()
        listOf("realtime_network_error", "realtime_service_error").forEachIndexed { index, code ->
            val a = f.begin()
            val flow = assertNotNull(a.confirm(assertIs(a.prepare())))
            val finals = mutableListOf<String>()
            val job = launch {
                flow.collect { update ->
                    when (val event = (update as? Update.Speech)?.event) {
                        is SpeechInputEvent.Final -> finals += event.text
                        is SpeechInputEvent.Failed -> {
                            assertEquals(code, event.code)
                            assertEquals(index + 1, f.closes)
                            assertEquals(index + 1, f.cancels)
                        }
                        else -> Unit
                    }
                }
            }
            runCurrent(); f.server(updated); advanceTimeBy(30); runCurrent()
            f.server(commit); f.server(final)
            if (index == 0) f.disconnect() else f.server("""{"type":"error","error":{"message":"synthetic"}}""")
            advanceTimeBy(15); runCurrent(); job.join()
            assertEquals(listOf("fixture final"), finals)
        }
    }

    private class Fixture(limits: RealtimeDictationLimits = RealtimeDictationLimits(), val clock: () -> Long) : Qwen3AsrPcmPlatform {
        val store = SettingsStore(object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = transform(data.value).also { data.value = it }
        })
        var keyAvailable = true
        var permission = true
        var call = false
        var connects = 0
        var starts = 0
        var closes = 0
        var cancels = 0
        val sent = mutableListOf<String>()
        private lateinit var listener: WebSocketListener
        private lateinit var socket: WebSocket
        val owner = ForegroundRealtimeDictation(store, { "synthetic-not-a-credential".takeIf { keyAvailable } }, this,
            { capture -> capture(); true }, { _, _ ->
                connects++
                val request = Request.Builder().url("https://fixture.invalid").build()
                LiveDictationSocket.open(WebSocket.Factory { req, callbacks ->
                    listener = callbacks
                    socket = object : WebSocket {
                        override fun request() = req
                        override fun queueSize() = 0L
                        override fun send(text: String) = sent.add(text)
                        override fun send(bytes: ByteString) = false
                        override fun close(code: Int, reason: String?) = false
                        override fun cancel() { cancels++ }
                    }
                    listener.onOpen(socket, Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
                    server(created)
                    socket
                }, request)
            }, clock, { call }, limits)
        fun begin() = owner.begin { true }
        fun server(text: String) = listener.onMessage(socket, text)
        fun disconnect() = listener.onFailure(socket, java.io.IOException("fixture disconnected"), null)
        suspend fun configure() {
            store.setRealtimeBillingAccepted(true)
            store.setRealtimeWorkspace("fixture")
            store.replaceRealtimeKeyRef("opaque-fixture-ref")
        }
        override fun hasRecordAudioPermission() = permission
        override fun open() = object : Qwen3AsrPcmPlatform.Recorder {
            private var closed = false
            override fun start() { starts++ }
            override fun read(pcm: ShortArray, offset: Int, count: Int): Int {
                assertFalse(closed)
                pcm[offset] = 0x1234
                return 1
            }
            override fun close() { assertFalse(closed); closed = true; closes++ }
        }
    }

    private companion object {
        const val created = """{"type":"session.created","session":{"id":"fixture"}}"""
        const val updated = """{"type":"session.updated","session":{"id":"fixture"}}"""
        const val commit = """{"type":"input_audio_buffer.committed","item_id":"fixture-item","previous_item_id":null}"""
        const val final = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"fixture-item","content_index":0,"transcript":"fixture final"}"""
    }
}
