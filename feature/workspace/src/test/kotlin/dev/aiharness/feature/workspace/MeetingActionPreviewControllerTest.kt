package dev.aiharness.feature.workspace

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingActionResponseParser
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.core.workspace.WorkspaceStore
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Only readMeeting is allowed. Every other store call fails and is counted as a write attempt. */
private class ReadOnlySyntheticMeetingStore {
    var meeting: MeetingView? = MeetingView("synthetic", "Synthetic title", "Plan on Friday.", "Old synthetic minutes")
    var writes = 0
    var reads = 0
    var readsFail = false
    val store = Proxy.newProxyInstance(WorkspaceStore::class.java.classLoader, arrayOf(WorkspaceStore::class.java)) { _, method, _ ->
        if (method.name != "readMeeting") {
            writes++
            error("Unexpected store operation: ${method.name}")
        }
        reads++
        if (readsFail) error("Synthetic store unavailable")
        meeting
    } as WorkspaceStore
}

@OptIn(ExperimentalCoroutinesApi::class)
class MeetingActionPreviewControllerTest {
    private val source = ReadOnlySyntheticMeetingStore()
    private var current = MeetingActionPreviewState()
    private var configuration = syntheticActionConfiguration()
    private var prepares = 0
    private var calls = 0
    private var selected = mutableListOf<MeetingActionConfiguration>()
    private var output: suspend kotlinx.coroutines.flow.FlowCollector<StreamChunk>.() -> Unit = {
        val snapshot = MeetingTranscriptSnapshot.capture(requireNotNull(source.meeting))
        emit(StreamChunk.TextDelta(0, actionResponse(snapshot)))
        emit(StreamChunk.Finish(FinishReason.STOP))
    }
    private val extractor = StreamingMeetingActionExtractor(
        MeetingActionConfigurationSource { prepares++; configuration },
        MeetingActionEngineFactory { bound ->
            selected += bound
            object : CompletionEngine {
                override val id = "synthetic-only"
                override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow { calls++; output() }
                override suspend fun stop() = Unit
            }
        },
    )

    private fun TestScope.controller(custom: MeetingActionExtractor = extractor) = MeetingActionPreviewController(
        "synthetic", source.store, custom, backgroundScope,
    ) { current = it }

    private fun assertReadOnly() = assertEquals(0, source.writes)

    @Test fun `prepare repeated taps confirmation and cancel before confirm produce zero engine calls`() = runTest {
        val controller = controller()
        controller.confirm(current.confirmationIdentity)
        controller.prepare()
        controller.prepare()
        assertEquals(MeetingActionPhase.PREPARING, current.phase)
        runCurrent()
        assertEquals(MeetingActionPhase.CONFIRM, current.phase)
        assertEquals(1, prepares)
        assertEquals("https://endpoint.invalid", current.target?.endpointHost)
        val shown = assertNotNull(current.confirmationIdentity)
        controller.dismissConfirmation(shown)
        controller.confirm(shown)
        runCurrent()
        assertEquals(MeetingActionPhase.CANCELLED, current.phase)
        assertEquals(0, calls)
        assertTrue(selected.isEmpty())
        assertNull(current.result)
        assertReadOnly()
    }

    @Test fun `immediate cancellation stops queued preparation without reading config or engine`() = runTest {
        val controller = controller()
        controller.prepare()
        controller.cancelBusy()
        runCurrent()
        assertEquals(0, prepares)
        assertEquals(0, calls)
        assertReadOnly()
    }

    @Test fun `confirm binds shown config and snapshot and reserves exactly one generation`() = runTest {
        val controller = controller()
        controller.prepare()
        runCurrent()
        val shown = current.target
        val snapshot = current.snapshot
        val identity = assertNotNull(current.confirmationIdentity)
        controller.confirm(identity)
        controller.confirm(identity)
        controller.prepare()
        assertEquals(MeetingActionPhase.RUNNING, current.phase)
        assertNull(current.confirmationIdentity)
        runCurrent()
        assertEquals(MeetingActionPhase.PREVIEW, current.phase)
        assertEquals(1, calls)
        assertEquals(shown, current.target)
        assertTrue(configuration === selected.single())
        assertEquals(snapshot?.source, current.result?.source)
        assertEquals("Old synthetic minutes", source.meeting?.summary)
        assertReadOnly()
    }

    @Test fun `config changed after display refuses engine and clears confirmation`() = runTest {
        val controller = controller()
        controller.prepare()
        runCurrent()
        configuration = syntheticActionConfiguration(host = "https://replacement.invalid/v1")
        controller.confirm(current.confirmationIdentity)
        runCurrent()
        assertEquals(MeetingActionPhase.FAILED, current.phase)
        assertEquals(MeetingActionError.CONFIGURATION_CHANGED, current.error)
        assertEquals(0, calls)
        assertNull(current.result)
        assertNull(current.target)
        controller.confirm(current.confirmationIdentity)
        runCurrent()
        assertEquals(0, calls)
        assertReadOnly()
    }

    @Test fun `changed source or deleted meeting before confirm refuses engine`() = runTest {
        val controller = controller()
        controller.prepare()
        runCurrent()
        source.meeting = source.meeting?.copy(transcript = "Changed synthetic transcript")
        controller.confirm(current.confirmationIdentity)
        runCurrent()
        assertEquals(MeetingActionError.SOURCE_CHANGED, current.error)
        assertEquals(0, calls)
        controller.prepare()
        runCurrent()
        source.meeting = null
        controller.confirm(current.confirmationIdentity)
        runCurrent()
        assertEquals(MeetingActionError.SOURCE_CHANGED, current.error)
        assertEquals(0, calls)
        assertReadOnly()
    }

    @Test fun `change during target preparation never presents a stale confirmation`() = runTest {
        val pending = CompletableDeferred<Unit>()
        val prepared = extractor.prepare()
        val controller = controller(object : MeetingActionExtractor {
            override suspend fun prepare(): PreparedMeetingActionExtraction { pending.await(); return prepared }
        })
        controller.prepare()
        runCurrent()
        source.meeting = source.meeting?.copy(transcript = "Changed while preparing")
        pending.complete(Unit)
        runCurrent()
        assertEquals(MeetingActionError.SOURCE_CHANGED, current.error)
        assertNull(current.target)
        assertEquals(0, calls)
        assertReadOnly()
    }

    @Test fun `empty candidates enter preview without any store writes`() = runTest {
        output = {
            emit(StreamChunk.TextDelta(0, actionResponse(MeetingTranscriptSnapshot.capture(requireNotNull(source.meeting)), empty = true)))
            emit(StreamChunk.Finish(FinishReason.STOP))
        }
        val controller = controller()
        controller.prepare(); runCurrent(); controller.confirm(current.confirmationIdentity); runCurrent()
        assertEquals(MeetingActionPhase.PREVIEW, current.phase)
        assertTrue(requireNotNull(current.result).candidates.isEmpty())
        assertEquals(1, calls)
        assertReadOnly()
    }

    @Test fun `new attempt discards old success while preparing and on bad JSON or exception`() = runTest {
        val controller = controller()
        controller.prepare(); runCurrent(); controller.confirm(current.confirmationIdentity); runCurrent()
        assertEquals(MeetingActionPhase.PREVIEW, current.phase)
        controller.prepare()
        assertNull(current.result)
        assertEquals(MeetingActionPhase.PREPARING, current.phase)
        runCurrent()
        output = { emit(StreamChunk.TextDelta(0, "broken JSON")); emit(StreamChunk.Finish(FinishReason.STOP)) }
        controller.confirm(current.confirmationIdentity); runCurrent()
        assertEquals(MeetingActionPhase.FAILED, current.phase)
        assertNull(current.result)
        output = { error("Synthetic generation exception") }
        controller.prepare(); runCurrent(); controller.confirm(current.confirmationIdentity); runCurrent()
        assertEquals(MeetingActionPhase.FAILED, current.phase)
        assertNull(current.result)
        assertEquals(3, calls)
        assertReadOnly()
    }

    @Test fun `blank transcript unavailable config and unreadable source fail without generation`() = runTest {
        val controller = controller()
        val original = requireNotNull(source.meeting)
        source.meeting = original.copy(transcript = " \n")
        controller.prepare(); runCurrent()
        assertEquals(MeetingActionError.TRANSCRIPT_EMPTY, current.error)
        assertEquals(0, prepares)
        source.meeting = original
        val failing = controller(object : MeetingActionExtractor {
            override suspend fun prepare(): PreparedMeetingActionExtraction = throw MeetingActionExtractionException(MeetingActionError.TARGET_UNAVAILABLE)
        })
        failing.prepare(); runCurrent()
        assertEquals(MeetingActionError.TARGET_UNAVAILABLE, current.error)
        source.readsFail = true
        controller.prepare(); runCurrent()
        assertEquals(MeetingActionPhase.FAILED, current.phase)
        assertEquals(0, calls)
        assertReadOnly()
    }

    @Test fun `cancellation after confirm but before dispatch never calls engine`() = runTest {
        val controller = controller()
        controller.prepare(); runCurrent(); controller.confirm(current.confirmationIdentity); controller.cancelBusy(); runCurrent()
        assertEquals(MeetingActionPhase.CANCELLED, current.phase)
        assertEquals(0, calls)
        assertReadOnly()
    }

    @Test fun `running cancellation stops fake collection without stale result`() = runTest {
        var stopped = false
        output = { try { awaitCancellation() } finally { stopped = true } }
        val controller = controller()
        controller.prepare(); runCurrent(); controller.confirm(current.confirmationIdentity); runCurrent()
        assertEquals(1, calls)
        controller.cancelBusy(); runCurrent()
        assertTrue(stopped)
        assertEquals(MeetingActionPhase.CANCELLED, current.phase)
        assertNull(current.result)
        assertReadOnly()
    }

    @Test fun `late noncooperative result after close or cancel never repopulates preview`() = runTest {
        val late = CompletableDeferred<Unit>()
        val snapshot = MeetingTranscriptSnapshot.capture(requireNotNull(source.meeting))
        val lateExtractor = object : MeetingActionExtractor {
            override suspend fun prepare() = object : PreparedMeetingActionExtraction {
                override val target = MeetingActionTarget("Synthetic", "fake", "https://endpoint.invalid")
                override suspend fun extract(snapshot: MeetingTranscriptSnapshot): MeetingActionCandidates = withContext(NonCancellable) {
                    late.await()
                    MeetingActionResponseParser.parse(actionResponse(snapshot), snapshot)
                }
            }
        }
        val controller = controller(lateExtractor)
        controller.prepare(); runCurrent(); controller.confirm(current.confirmationIdentity); runCurrent()
        controller.close()
        late.complete(Unit); runCurrent()
        assertEquals(MeetingActionPhase.IDLE, current.phase)
        assertNull(current.result)
        assertNull(current.snapshot)
        assertEquals(snapshot.source.meetingId, "synthetic")
        assertReadOnly()
    }

    @Test fun `source changed while running or after preview invalidates and cancels request`() = runTest {
        var stopped = false
        output = { try { awaitCancellation() } finally { stopped = true } }
        val controller = controller()
        controller.prepare(); runCurrent(); controller.confirm(current.confirmationIdentity); runCurrent()
        source.meeting = source.meeting?.copy(transcript = "Changed during request")
        advanceTimeBy(501); runCurrent()
        assertEquals(MeetingActionError.SOURCE_CHANGED, current.error)
        assertTrue(stopped)
        assertNull(current.result)
        output = {
            emit(StreamChunk.TextDelta(0, actionResponse(MeetingTranscriptSnapshot.capture(requireNotNull(source.meeting)), empty = true)))
            emit(StreamChunk.Finish(FinishReason.STOP))
        }
        controller.prepare(); runCurrent(); controller.confirm(current.confirmationIdentity); runCurrent()
        assertEquals(MeetingActionPhase.PREVIEW, current.phase)
        source.meeting = source.meeting?.copy(transcript = "Changed after request")
        advanceTimeBy(501); runCurrent()
        assertEquals(MeetingActionError.SOURCE_CHANGED, current.error)
        assertNull(current.result)
        assertReadOnly()
    }

    @Test fun `source changed before response publication rejects completed candidates immediately`() = runTest {
        val controller = controller(object : MeetingActionExtractor {
            override suspend fun prepare() = object : PreparedMeetingActionExtraction {
                override val target = MeetingActionTarget("Synthetic", "fake", "https://endpoint.invalid")
                override suspend fun extract(snapshot: MeetingTranscriptSnapshot): MeetingActionCandidates {
                    source.meeting = source.meeting?.copy(transcript = "Changed in flight")
                    return MeetingActionResponseParser.parse(actionResponse(snapshot), snapshot)
                }
            }
        })
        controller.prepare(); runCurrent(); controller.confirm(current.confirmationIdentity); runCurrent()
        assertEquals(MeetingActionError.SOURCE_CHANGED, current.error)
        assertNull(current.result)
        assertReadOnly()
    }

    @Test fun `late preparation after dismiss cannot show confirmation`() = runTest {
        val pending = CompletableDeferred<Unit>()
        val request = extractor.prepare()
        val controller = controller(object : MeetingActionExtractor {
            override suspend fun prepare(): PreparedMeetingActionExtraction = withContext(NonCancellable) { pending.await(); request }
        })
        controller.prepare(); runCurrent(); controller.cancelBusy(); pending.complete(Unit); runCurrent()
        assertEquals(MeetingActionPhase.CANCELLED, current.phase)
        assertNull(current.target)
        assertEquals(0, calls)
        assertReadOnly()
    }

    @Test fun `missing and foreign identities leave the displayed confirmation untouched`() = runTest {
        val other = controller()
        other.prepare(); runCurrent()
        val foreign = assertNotNull(current.confirmationIdentity)
        other.close()
        val controller = controller()
        controller.prepare(); runCurrent()
        val displayed = current
        val reads = source.reads
        val preparedCount = prepares
        controller.confirm(null); controller.confirm(foreign)
        controller.dismissConfirmation(null); controller.dismissConfirmation(foreign)
        controller.cancelBusy()
        runCurrent()
        assertSame(displayed, current)
        assertEquals(reads, source.reads)
        assertEquals(preparedCount, prepares)
        assertEquals(0, calls)
        controller.confirm(assertNotNull(displayed.confirmationIdentity)); runCurrent()
        assertEquals(1, calls)
        assertEquals(MeetingActionPhase.PREVIEW, current.phase)
        assertReadOnly()
    }

    @Test fun `identical reprepare rejects old confirm and dismiss without consuming fresh consent`() = runTest {
        val controller = controller()
        controller.prepare(); runCurrent()
        val displayed = current
        val stale = assertNotNull(displayed.confirmationIdentity)
        controller.dismissConfirmation(stale)
        assertEquals(MeetingActionPhase.CANCELLED, current.phase)
        assertNull(current.confirmationIdentity)
        controller.prepare(); runCurrent()
        val replacement = current
        val fresh = assertNotNull(replacement.confirmationIdentity)
        assertNotSame(stale, fresh)
        assertEquals(displayed.target, replacement.target)
        assertEquals(displayed.snapshot?.source, replacement.snapshot?.source)
        assertEquals(displayed.snapshot?.transcript, replacement.snapshot?.transcript)
        val reads = source.reads
        controller.confirm(stale); controller.dismissConfirmation(stale); runCurrent()
        assertSame(replacement, current)
        assertEquals(reads, source.reads)
        assertEquals(0, calls)
        controller.dismissConfirmation(fresh)
        assertEquals(MeetingActionPhase.CANCELLED, current.phase)
        assertNull(current.confirmationIdentity)
        assertReadOnly()
    }

    @Test fun `source invalidation and replacement revoke the old confirmation`() = runTest {
        val controller = controller()
        controller.prepare(); runCurrent()
        val first = current
        val stale = assertNotNull(first.confirmationIdentity)
        source.meeting = source.meeting?.copy(transcript = "Plan for the replacement synthetic transcript")
        advanceTimeBy(501); runCurrent()
        assertEquals(MeetingActionPhase.FAILED, current.phase)
        assertEquals(MeetingActionError.SOURCE_CHANGED, current.error)
        assertNull(current.confirmationIdentity)
        configuration = syntheticActionConfiguration(host = "https://replacement.invalid/v1")
        controller.prepare(); runCurrent()
        val replacement = current
        val fresh = assertNotNull(replacement.confirmationIdentity)
        assertFalse(first.target == replacement.target)
        assertFalse(first.snapshot?.source == replacement.snapshot?.source)
        val reads = source.reads
        controller.confirm(stale); controller.dismissConfirmation(stale); runCurrent()
        assertSame(replacement, current)
        assertEquals(reads, source.reads)
        assertEquals(0, calls)
        controller.confirm(fresh); runCurrent()
        assertEquals(1, calls)
        assertEquals(replacement.snapshot?.source, current.result?.source)
        assertSame(configuration, selected.single())
        assertReadOnly()
    }

    @Test fun `close and reopen revoke earlier page consent even for the same request`() = runTest {
        val controller = controller()
        controller.prepare(); runCurrent()
        val stale = assertNotNull(current.confirmationIdentity)
        controller.close()
        assertEquals(MeetingActionPhase.IDLE, current.phase)
        assertNull(current.confirmationIdentity)
        controller.prepare(); runCurrent()
        val replacement = current
        val reads = source.reads
        controller.confirm(stale); controller.dismissConfirmation(stale); runCurrent()
        assertSame(replacement, current)
        assertEquals(reads, source.reads)
        assertEquals(0, calls)
        controller.confirm(assertNotNull(replacement.confirmationIdentity)); runCurrent()
        assertEquals(1, calls)
        assertReadOnly()
    }

    @Test fun `dismissals do not stop preparing or running but independent busy cancel does`() = runTest {
        var stopped = false
        output = { try { awaitCancellation() } finally { stopped = true } }
        val controller = controller()
        controller.prepare(); runCurrent()
        val stale = assertNotNull(current.confirmationIdentity)
        controller.dismissConfirmation(stale)
        controller.prepare()
        assertNull(current.confirmationIdentity)
        controller.dismissConfirmation(stale)
        assertEquals(MeetingActionPhase.PREPARING, current.phase)
        runCurrent()
        val fresh = assertNotNull(current.confirmationIdentity)
        controller.confirm(fresh)
        val running = current
        assertEquals(MeetingActionPhase.RUNNING, running.phase)
        assertNull(running.confirmationIdentity)
        controller.dismissConfirmation(stale); controller.dismissConfirmation(fresh)
        controller.confirm(fresh); runCurrent()
        assertSame(running, current)
        assertEquals(1, calls)
        assertFalse(stopped)
        controller.cancelBusy(); runCurrent()
        assertTrue(stopped)
        assertEquals(MeetingActionPhase.CANCELLED, current.phase)
        assertReadOnly()
    }

    @Test fun `meeting viewmodel exposes real prepare confirm and close actions without minutes runner`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val vm = MeetingDetailViewModel(SavedStateHandle(mapOf("meetingId" to "synthetic")), source.store,
                DocumentAiRunner { error("Minutes must not be generated") }, FakeOnlineAudio(), extractor, FakeMeetingTodoRepository())
            runCurrent()
            vm.prepareActions(); runCurrent()
            assertEquals(MeetingActionPhase.CONFIRM, vm.state.value.actions.phase)
            assertEquals(0, calls)
            vm.confirmActions(assertNotNull(vm.state.value.actions.confirmationIdentity)); runCurrent()
            assertEquals(MeetingActionPhase.PREVIEW, vm.state.value.actions.phase)
            assertEquals(1, calls)
            assertEquals("Old synthetic minutes", vm.state.value.summary)
            vm.closeActions(); runCurrent()
            assertEquals(MeetingActionPhase.IDLE, vm.state.value.actions.phase)
            assertNull(vm.state.value.actions.result)
            vm.viewModelScope.cancel()
            assertReadOnly()
        } finally { Dispatchers.resetMain() }
    }
}
