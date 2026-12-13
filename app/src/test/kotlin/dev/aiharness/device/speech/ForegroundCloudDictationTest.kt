package dev.aiharness.device.speech

import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.settings.SettingsStore.AsrSettings
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.CloudDictationOwner
import dev.aiharness.device.CloudDictationRequestResolver
import dev.aiharness.device.CloudDictationTransportAdapter
import dev.aiharness.feature.chat.ChatCloudDictationSource.Proposal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundCloudDictationTest {
    @Test fun disabledStartAndExactOneUseApproval() = runTest {
        val f = Fixture()
        assertNull(f.source.begin("chat") { true })
        assertEquals(0, f.reads)
        f.enabled.value = true
        assertEquals(0, f.reads)
        val a = assertNotNull(f.source.begin("chat") { true })
        val shown = assertNotNull(a.propose())
        assertEquals("https://voice.fixture.invalid", shown.origin)
        assertEquals("Synthetic", shown.provider)
        assertEquals("fixture-asr", shown.modelOrOperation)
        assertNull(a.confirm(Proposal(shown.provider, shown.modelOrOperation, false, shown.origin)))
        assertEquals(0, f.micStarts)
        assertEquals(0, f.calls.size)
        val events = assertNotNull(a.confirm(shown))
        assertNull(a.confirm(shown))
        val job = launch { events.collect {} }
        runCurrent()
        assertEquals(1, f.micStarts)
        assertEquals(0, f.calls.size)
        a.revoke(); job.cancel(); runCurrent()
        assertEquals(1, f.micCloses)
    }

    @Test fun dismissalSameChatReplacementAndDisableRejectStalePositive() = runTest {
        val f = Fixture().also { it.enabled.value = true }
        val first = assertNotNull(f.source.begin("same") { true })
        val old = assertNotNull(first.propose())
        first.revoke()
        assertNull(first.confirm(old))
        val second = assertNotNull(f.source.begin("same") { true })
        val stale = assertNotNull(second.propose())
        val third = assertNotNull(f.source.begin("same") { true })
        val shown = assertNotNull(third.propose())
        assertNull(second.confirm(stale))
        f.enabled.value = false
        assertNull(third.confirm(shown))
        assertEquals(0, f.micStarts)
        assertTrue(f.calls.isEmpty())
        third.revoke()
    }

    @Test fun changedRecipientBetweenDialogAndMicDoesNotStartCapture() = runTest {
        val f = Fixture().also { it.enabled.value = true }
        val a = assertNotNull(f.source.begin("chat") { true })
        val shown = assertNotNull(a.propose())
        f.base = "https://voice.fixture.invalid/new-prefix/v1" // Displayed origin did not change.
        val events = mutableListOf<SpeechInputEvent>()
        assertNotNull(a.confirm(shown)).collect { events += it }
        assertEquals(listOf<SpeechInputEvent>(SpeechInputEvent.Failed("cloud_recipient_changed")), events)
        assertEquals(0, f.micStarts)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun absentPermissionPreventsPreparationCaptureAndUpload() = runTest {
        val f = Fixture().also { it.enabled.value = true; it.permission = false }
        val a = assertNotNull(f.source.begin("chat") { true })
        val shown = assertNotNull(a.propose())
        val events = mutableListOf<SpeechInputEvent>()
        assertNotNull(a.confirm(shown)).collect { events += it }
        assertEquals(listOf<SpeechInputEvent>(SpeechInputEvent.Failed("record_audio_permission_missing")), events)
        assertEquals(0, f.micStarts)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun oneFlightStopsOnSecondBoundaryWithoutQueueAndSuppressesLateHttpReply() = runTest {
        val f = Fixture().also { it.enabled.value = true }
        val a = assertNotNull(f.source.begin("chat") { true })
        val captured = mutableListOf<SpeechInputEvent>()
        val job = launch { assertNotNull(a.confirm(assertNotNull(a.propose()))).collect { captured += it } }
        runCurrent()
        val first = byteArrayOf(1, 2)
        assertTrue(f.offer(first)); runCurrent()
        val call = f.calls.single()
        assertTrue(first.all { it != 0.toByte() })
        val second = byteArrayOf(3, 4)
        assertFalse(f.offer(second)); runCurrent()
        call.reply()
        runCurrent()
        assertEquals(listOf<SpeechInputEvent>(SpeechInputEvent.Failed("cloud_backpressure")), captured)
        assertTrue(job.isCompleted)
        assertTrue(call.cancelled)
        assertTrue(first.all { it == 0.toByte() })
        assertTrue(second.all { it == 0.toByte() })
        assertEquals(1, f.calls.size)
        assertEquals(1, f.micCloses)
    }

    @Test fun acceptedSpeechDeliveredOnceAndStopNeverStartsAnotherCall() = runTest {
        val f = Fixture().also { it.enabled.value = true }
        val a = assertNotNull(f.source.begin("chat") { true })
        val captured = mutableListOf<SpeechInputEvent>()
        val job = launch { assertNotNull(a.confirm(assertNotNull(a.propose()))).collect { captured += it } }
        runCurrent()
        assertTrue(f.offer(byteArrayOf(1, 2))); runCurrent()
        f.calls.single().reply(); runCurrent()
        assertEquals(listOf<SpeechInputEvent>(SpeechInputEvent.Final(0, "synthetic", SpeechInputRoute.CLOUD)), captured)
        a.revoke(); job.cancel(); runCurrent()
        assertEquals(1, f.calls.size)
        assertEquals(1, f.micCloses)
    }

    @Test fun disabledOrOffPageWhileFreshReadIsSuspendedCannotEnterHttp() = runTest {
        val f = Fixture().also { it.enabled.value = true }
        var current = true
        val a = assertNotNull(f.source.begin("chat") { current })
        val events = mutableListOf<SpeechInputEvent>()
        val job = launch { assertNotNull(a.confirm(assertNotNull(a.propose()))).collect { events += it } }
        runCurrent()
        f.onRead = { current = false }
        assertTrue(f.offer(byteArrayOf(1, 2))); runCurrent()
        assertTrue(f.calls.isEmpty())
        assertTrue(events.isEmpty())
        assertTrue(job.isCompleted)
    }

    @Test fun disablingRevokesPendingWorkerAdmissionBeforePublishingOff() = runTest {
        val f = Fixture().also { it.enabled.value = true }
        f.beforeStart = {
            f.source.updateEnabled(false)
            assertFalse(f.source.enabled.value)
            // Prove the admission is already closed, without advancing the test dispatcher.
            assertFailsWith<CancellationException> { it.commitStart() }
        }
        val a = assertNotNull(f.source.begin("chat") { true })
        val events = mutableListOf<SpeechInputEvent>()
        assertNotNull(a.confirm(assertNotNull(a.propose()))).collect { events += it }
        assertTrue(events.isEmpty())
        assertEquals(0, f.micStarts)
        assertTrue(f.calls.isEmpty())
    }

    private class Fixture {
        val enabled = MutableStateFlow(false)
        var permission = true
        var base = "https://voice.fixture.invalid/speech/v1"
        var reads = 0
        var onRead: suspend () -> Unit = {}
        var micStarts = 0
        var micCloses = 0
        val calls = mutableListOf<FakeCall>()
        private var handoff: ((ByteArray) -> Boolean)? = null
        private val reject = MutableStateFlow(false)
        private val transport = CloudDictationTransportAdapter.forTesting { request ->
            FakeCall(request).also { calls += it }
        }
        private val owner = CloudDictationOwner {
            CloudDictationRequestResolver(
                readSettings = { reads++; onRead(); if (enabled.value) AsrSettings("fixture", "fixture-asr") else null },
                readProviders = { listOf(ProviderEntity("fixture", "Synthetic", ProviderRepository.API_OPENAI, base,
                    "synthetic-ref", createdAt = 1)) },
                readCredential = { "synthetic-bearer-a" },
                transport = transport,
            )
        }
        var beforeStart: (CloudMicStartAdmission) -> Unit = {}
        val source = ForegroundCloudDictation(owner, { permission }, enabled) { _, authorize, admission, pcm ->
            if (!authorize()) throw CloudCaptureFailure("cloud_recipient_changed")
            beforeStart(admission)
            admission.commitStart()
            micStarts++
            handoff = pcm
            try {
                reject.collect { if (it) throw CloudCaptureFailure("cloud_backpressure") }
                awaitCancellation()
            } finally {
                handoff = null
                micCloses++
            }
        }
        fun offer(bytes: ByteArray): Boolean = checkNotNull(handoff)(bytes).also { accepted ->
            if (!accepted) { bytes.fill(0); reject.value = true }
        }
    }

    private class FakeCall(private val request: Request) : Call {
        lateinit var callback: Callback
        var cancelled = false
        override fun request() = request
        override fun enqueue(responseCallback: Callback) { callback = responseCallback }
        fun reply() = callback.onResponse(this, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(200).message("ok").body("""{"text":"synthetic"}""".toResponseBody()).build())
        override fun execute(): Response = error("No synchronous calls")
        override fun cancel() { cancelled = true }
        override fun isCanceled() = cancelled
        override fun isExecuted() = ::callback.isInitialized
        override fun timeout() = Timeout.NONE
        override fun clone() = error("No retries")
    }
}
