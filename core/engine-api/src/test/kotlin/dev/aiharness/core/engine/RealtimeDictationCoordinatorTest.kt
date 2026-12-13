package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationCoordinator.CaptureHandle
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import dev.aiharness.core.engine.SpeechInputSession.Phase
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test

class RealtimeDictationCoordinatorTest {
    @Test
    fun `previews replace and clear and only an explicit clean end completes`() {
        val owner = RealtimeDictationCoordinator()
        owner.assertSnapshot(null, Phase.IDLE)
        val handle = owner.ready()
        val id = owner.draftId()
        owner.onFrame(handle, FIRST_COMMIT)
        owner.onFrame(handle, preview("first", 7, "First ", "guess"))
        owner.assertSnapshot(id, Phase.LISTENING, partials = mapOf(0 to "First guess"))
        owner.onFrame(handle, preview("first", 7, "Revised ", "guess"))
        owner.assertSnapshot(id, Phase.LISTENING, partials = mapOf(0 to "Revised guess"))
        owner.onFrame(handle, preview("first", 7, "", ""))
        owner.assertSnapshot(id, Phase.LISTENING)

        owner.onFrame(handle, FIRST_FINAL)
        owner.onFrame(handle, SECOND_COMMIT)
        owner.onFrame(handle, SECOND_PREVIEW)
        owner.onFrame(handle, FIRST_FINAL) // Exact replay must not disturb the newer preview.
        owner.assertSnapshot(id, Phase.LISTENING, partials = SECOND_PARTIALS, finals = FIRST_FINALS)
        assertTrue(owner.recordFinishIntent(handle))
        assertFalse(owner.recordFinishIntent(handle))
        owner.assertSnapshot(id, Phase.LISTENING, partials = SECOND_PARTIALS, finals = FIRST_FINALS)
        owner.onFrame(handle, SECOND_FINAL)
        val finals = FIRST_FINALS + (1 to "Second final.")
        owner.assertSnapshot(id, Phase.LISTENING, finals = finals)
        owner.onFrame(handle, FINISHED)
        owner.assertSnapshot(id, Phase.COMPLETED, finals = finals)
        owner.assertInert(handle)

        owner.begin()
        val nextId = owner.draftId()
        assertNotSame(id, nextId)
        owner.assertSnapshot(nextId, Phase.LISTENING)
    }

    @Test
    fun `protocol fault keeps accepted finals clears preview and retires handle`() {
        val owner = RealtimeDictationCoordinator()
        val handle = owner.withPendingItem()
        val id = owner.draftId()
        owner.onFrame(handle, final("second", 20, "Wrong content index."))
        owner.assertFailed(id)
        owner.assertInert(handle)
    }

    @Test
    fun `EOF after local finish intent is not a successful end`() {
        val owner = RealtimeDictationCoordinator()
        val handle = owner.withPendingItem()
        val id = owner.draftId()
        assertTrue(owner.recordFinishIntent(handle))
        owner.onEof(handle)
        owner.assertFailed(id)
        owner.assertInert(handle)
    }

    @Test
    fun `finished frame without local finish intent fails even with all items finalized`() {
        val owner = RealtimeDictationCoordinator()
        val handle = owner.ready()
        val id = owner.draftId()
        owner.onFrame(handle, FIRST_COMMIT)
        owner.onFrame(handle, FIRST_FINAL)
        owner.assertSnapshot(id, Phase.LISTENING, finals = FIRST_FINALS)
        owner.onFrame(handle, FINISHED)
        owner.assertFailed(id)
        owner.assertInert(handle)
    }

    @Test
    fun `finished frame fails for an unresolved item whose preview was cleared`() {
        val owner = RealtimeDictationCoordinator()
        val handle = owner.withPendingItem()
        val id = owner.draftId()
        owner.onFrame(handle, preview("second", 19, "", ""))
        assertTrue(owner.recordFinishIntent(handle))
        owner.assertSnapshot(id, Phase.LISTENING, finals = FIRST_FINALS)
        owner.onFrame(handle, FINISHED)
        owner.assertFailed(id)
        owner.assertInert(handle)
    }

    @Test
    fun `Stop with or without finish intent keeps only accepted finals and never drains`() {
        for (finishing in listOf(false, true)) {
            val owner = RealtimeDictationCoordinator()
            val handle = owner.withPendingItem()
            val id = owner.draftId()
            if (finishing) assertTrue(owner.recordFinishIntent(handle))
            owner.stop(handle)
            owner.assertSnapshot(
                id,
                Phase.FAILED,
                finals = FIRST_FINALS,
                failure = SpeechInputEvent.Failed("realtime_dictation_stopped"),
            )
            owner.assertInert(handle)
        }
    }

    @Test
    fun `Cancel while finishing discards both preview and accepted finals`() {
        val owner = RealtimeDictationCoordinator()
        val handle = owner.withPendingItem()
        val id = owner.draftId()
        assertTrue(owner.recordFinishIntent(handle))
        owner.cancel(handle)
        owner.assertSnapshot(id, Phase.CANCELLED)
        owner.assertInert(handle)
    }

    @Test
    fun `replacement and foreign handles cannot affect an active capture with reused wire IDs`() {
        val owner = RealtimeDictationCoordinator()
        val old = owner.withPendingItem()
        val oldId = owner.draftId()
        val foreign = RealtimeDictationCoordinator()
        val foreignHandle = foreign.withPendingItem()
        val foreignDraft = foreign.state.value

        val next = owner.begin()
        val nextId = owner.draftId()
        assertNotSame(old, next)
        assertNotSame(oldId, nextId)
        owner.assertSnapshot(nextId, Phase.LISTENING)
        owner.onFrame(next, CREATED)
        // Try the intents while the real capture is in the exact phase that would accept them.
        assertFalse(owner.recordUpdateIntent(old))
        assertFalse(owner.recordUpdateIntent(foreignHandle))
        assertTrue(owner.recordUpdateIntent(next))
        owner.onFrame(next, UPDATED)
        owner.onFrame(next, FIRST_COMMIT)
        owner.onFrame(next, FIRST_FINAL)
        owner.onFrame(next, SECOND_COMMIT)
        owner.onFrame(next, preview("second", 19, "New ", "draft"))
        owner.assertSnapshot(nextId, Phase.LISTENING, partials = mapOf(1 to "New draft"), finals = FIRST_FINALS)

        // Replay enough ignored frames to exhaust the protocol's frame quota if misrouted.
        repeat(400) {
            owner.onFrame(old, IGNORED)
            owner.onFrame(foreignHandle, IGNORED)
        }
        owner.assertSnapshot(nextId, Phase.LISTENING, partials = mapOf(1 to "New draft"), finals = FIRST_FINALS)
        owner.assertInert(old)
        owner.assertInert(foreignHandle)
        foreign.assertInert(next)
        assertSame(foreignDraft, foreign.state.value)

        owner.onFrame(next, final("second", 19, "New final."))
        owner.assertSnapshot(nextId, Phase.LISTENING, finals = FIRST_FINALS + (1 to "New final."))
        assertTrue(owner.recordFinishIntent(next))
        owner.onFrame(next, FINISHED)
        owner.assertSnapshot(nextId, Phase.COMPLETED, finals = FIRST_FINALS + (1 to "New final."))
    }

    @Test
    fun `inline observation cannot interrupt replacement or revive the cancelled binding`() = runBlocking {
        val owner = RealtimeDictationCoordinator()
        val old = owner.withPendingItem()
        val oldId = owner.draftId()
        val cancelled = mutableListOf<SpeechInputSession.Snapshot>()
        val nestedBegins = mutableListOf<Result<CaptureHandle>>()
        // This exercises synchronous StateFlow resumption, not parallel or concurrent use.
        val observer = launch(Dispatchers.Unconfined) {
            owner.state.collect { snapshot ->
                if (snapshot.phase == Phase.CANCELLED) {
                    cancelled += snapshot
                    owner.assertInert(old)
                    nestedBegins += runCatching { owner.begin() }
                } else if (snapshot.phase == Phase.LISTENING && snapshot.id !== oldId && nestedBegins.size == 1) {
                    owner.assertInert(old)
                    nestedBegins += runCatching { owner.begin() }
                }
            }
        }
        try {
            val next = owner.begin()
            assertEquals(listOf(SpeechInputSession.Snapshot(oldId, Phase.CANCELLED)), cancelled)
            assertEquals(2, nestedBegins.size)
            nestedBegins.forEach { assertIs<IllegalStateException>(it.exceptionOrNull()) }
            val nextId = owner.draftId()
            assertNotSame(oldId, nextId)
            owner.assertSnapshot(nextId, Phase.LISTENING)
            owner.ready(next)
            owner.onFrame(next, FIRST_COMMIT)
            owner.onFrame(next, FIRST_FINAL)
            owner.assertSnapshot(nextId, Phase.LISTENING, finals = FIRST_FINALS)
        } finally {
            observer.cancel()
        }
    }

    private fun RealtimeDictationCoordinator.draftId() = assertNotNull(state.value.id)

    private fun RealtimeDictationCoordinator.ready(handle: CaptureHandle = begin()): CaptureHandle {
        onFrame(handle, CREATED)
        assertTrue(recordUpdateIntent(handle))
        onFrame(handle, UPDATED)
        return handle
    }

    private fun RealtimeDictationCoordinator.withPendingItem(): CaptureHandle {
        val handle = ready()
        val id = draftId()
        onFrame(handle, FIRST_COMMIT)
        onFrame(handle, FIRST_FINAL)
        onFrame(handle, SECOND_COMMIT)
        onFrame(handle, SECOND_PREVIEW)
        assertSnapshot(id, Phase.LISTENING, partials = SECOND_PARTIALS, finals = FIRST_FINALS)
        return handle
    }

    private fun RealtimeDictationCoordinator.assertInert(handle: CaptureHandle) {
        val before = state.value
        assertFalse(recordUpdateIntent(handle))
        assertFalse(recordFinishIntent(handle))
        onFrame(handle, SECOND_FINAL)
        onFrame(handle, FINISHED)
        onFrame(handle, "not JSON")
        onEof(handle)
        stop(handle)
        cancel(handle)
        assertSame(before, state.value)
    }

    private fun RealtimeDictationCoordinator.assertFailed(id: SpeechInputSession.Id) = assertSnapshot(
        id,
        Phase.FAILED,
        finals = FIRST_FINALS,
        failure = SpeechInputEvent.Failed("realtime_dictation_result_invalid"),
    )

    private fun RealtimeDictationCoordinator.assertSnapshot(
        id: SpeechInputSession.Id?,
        phase: Phase,
        partials: Map<Int, String> = emptyMap(),
        finals: Map<Int, String> = emptyMap(),
        failure: SpeechInputEvent.Failed? = null,
    ) = assertEquals(
        SpeechInputSession.Snapshot(
            id = id,
            phase = phase,
            partials = partials.mapValues { (index, text) -> SpeechInputEvent.Partial(index, text, CLOUD) },
            finals = finals.mapValues { (index, text) -> SpeechInputEvent.Final(index, text, CLOUD) },
            failure = failure,
        ),
        state.value,
    )

    private companion object {
        const val CREATED = """{"type":"session.created","session":{"id":"shared-wire"}}"""
        const val UPDATED = """{"type":"session.updated","session":{"id":"shared-wire"}}"""
        const val FINISHED = """{"type":"session.finished","event_id":"finished"}"""
        const val IGNORED = """{"type":"input_audio_buffer.speech_started"}"""
        const val FIRST_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"first","previous_item_id":null}"""
        const val SECOND_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"second","previous_item_id":"first"}"""
        val FIRST_FINAL = final("first", 7, "First final.")
        val SECOND_FINAL = final("second", 19, "Second final.")
        val SECOND_PREVIEW = preview("second", 19, "Second ", "draft")
        val FIRST_FINALS = mapOf(0 to "First final.")
        val SECOND_PARTIALS = mapOf(1 to "Second draft")

        // All substituted strings below are fixed JSON-safe fixture values.
        fun preview(item: String, index: Int, text: String, stash: String) =
            """{"type":"conversation.item.input_audio_transcription.text","item_id":"$item","content_index":$index,"text":"$text","stash":"$stash"}"""

        fun final(item: String, index: Int, text: String) =
            """{"type":"conversation.item.input_audio_transcription.completed","item_id":"$item","content_index":$index,"transcript":"$text"}"""
    }
}
