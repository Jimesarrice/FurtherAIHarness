package dev.aiharness.core.engine

import dev.aiharness.core.engine.SpeechInputEvent.Completed
import dev.aiharness.core.engine.SpeechInputEvent.Failed
import dev.aiharness.core.engine.SpeechInputEvent.Final
import dev.aiharness.core.engine.SpeechInputEvent.Partial
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import dev.aiharness.core.engine.SpeechInputSession.Phase
import dev.aiharness.core.engine.SpeechInputSession.Snapshot
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import org.junit.Test

class RealtimeDictationEventProjectionTest {
    @Test
    fun `preview replaces the whole hypothesis and an explicit empty preview clears it`() {
        val capture = Capture()
        capture.ready()
        capture.frame(FIRST_COMMIT)
        capture.frame(preview("first", "First ", "guess"), Partial(0, "First guess", CLOUD))
        capture.frame(preview("first", "First ", "guess"))
        capture.frame(preview("first", "Revised", ""), Partial(0, "Revised", CLOUD))
        assertEquals(mapOf(0 to Partial(0, "Revised", CLOUD)), capture.draft.partials)
        capture.frame(preview("first", "", ""), Partial(0, "", CLOUD))
        assertTrue(capture.draft.partials.isEmpty())
        assertTrue(capture.draft.finals.isEmpty())
        capture.frame(preview("first", "", ""))
    }

    @Test
    fun `first acceptance and legal last final each project once before clean completion`() {
        val capture = Capture()
        capture.feedDraft()
        val draft = capture.draft
        capture.frame(FIRST_FINAL)
        assertSame(draft, capture.draft)
        capture.step { source.requestFinish(handle) }
        assertEquals(Phase.LISTENING, capture.draft.phase)
        capture.frame(SECOND_FINAL, SECOND_RESULT)
        assertEquals(mapOf(0 to FIRST_RESULT, 1 to SECOND_RESULT), capture.draft.finals)
        assertTrue(capture.draft.partials.isEmpty())
        capture.frame(FINISHED, Completed)
        assertEquals(Phase.COMPLETED, capture.draft.phase)
        assertEquals(listOf("session.update", "session.finish", "closed"), capture.observations)
        capture.assertInert()
    }

    @Test
    fun `source failure projects the stored failure and discards only pending text`() {
        val capture = Capture()
        capture.feedDraft()
        capture.frame("""{"type":"error"}""", INVALID)
        capture.assertFailed(INVALID)
        capture.assertInert()
    }

    @Test
    fun `timeout on tick fails without promoting a draft or accepting a late final`() {
        val capture = Capture()
        capture.feedDraft()
        capture.step { source.requestFinish(handle) }
        capture.clock += 4.seconds
        capture.step { source.tick(handle) }
        capture.clock += 1.seconds
        capture.step(INVALID) { source.tick(handle) }
        capture.assertFailed(INVALID)
        assertEquals(listOf("session.update", "session.finish", "closed"), capture.observations)
        capture.assertInert()
    }

    @Test
    fun `Stop projects immediate failure even while protocol finish is pending`() {
        val capture = Capture()
        capture.feedDraft()
        capture.step { source.requestFinish(handle) }
        capture.step(STOPPED) { source.stop(handle) }
        capture.assertFailed(STOPPED)
        capture.assertInert()
    }

    @Test
    fun `Cancel emits nothing and downstream invalidation is the owners responsibility`() {
        val capture = Capture()
        capture.feedDraft()
        val draft = capture.draft
        capture.step(compareDrafts = false) { source.cancel(handle) }
        assertEquals(Snapshot(capture.id, Phase.CANCELLED), capture.source.snapshot)
        assertSame(draft, capture.draft)
        capture.cancelDownstream()
        capture.assertInert()
    }

    @Test
    fun `replacement and stale or foreign identities cannot project a current change`() {
        val old = Capture()
        old.feedDraft()
        val before = old.source.snapshot
        val current = Capture(clock = old.clock, source = old.source)
        val newSnapshot = current.source.snapshot
        assertNotSame(old.id, current.id)
        assertNull(project(old.id, before, newSnapshot))
        assertNull(project(current.id, before, newSnapshot))
        old.cancelDownstream()
        current.ready()
        current.frame(FIRST_COMMIT)
        val foreign = Capture()
        foreign.ready()
        val start = current.source.snapshot
        current.step { source.onFrame(old.handle, FIRST_FINAL) }
        current.step { source.onFrame(foreign.handle, FIRST_FINAL) }
        assertSame(start, current.source.snapshot)
        current.frame(FIRST_FINAL, FIRST_RESULT)
        val accepted = current.source.snapshot
        assertNull(project(old.id, start, accepted))
        assertNull(project(foreign.id, start, accepted))
        assertNull(project(current.id, foreign.source.snapshot, accepted))
        val downstream = current.draft
        current.step { source.onFrame(old.handle, FIRST_FINAL) }
        assertSame(downstream, current.draft)
    }

    @Test
    fun `a sampled gap joining two finals or a final and completion is not replayed`() {
        val capture = Capture()
        capture.ready()
        capture.frame(FIRST_COMMIT)
        val beforeFirst = capture.source.snapshot
        capture.frame(FIRST_FINAL, FIRST_RESULT)
        capture.frame(SECOND_COMMIT)
        capture.frame(preview("second", "Second ", "draft"), SECOND_DRAFT)
        val beforeSecond = capture.source.snapshot
        capture.step { source.requestFinish(handle) }
        capture.frame(SECOND_FINAL, SECOND_RESULT)
        assertNull(project(capture.id, beforeFirst, capture.source.snapshot))
        capture.frame(FINISHED, Completed)
        assertNull(project(capture.id, beforeSecond, capture.source.snapshot))
    }

    @Test
    fun `unrelated preview changes cannot be hidden by a final or a partial`() {
        // Synthetic pairs exercise the conservative boundary, not extra wire behaviors.
        val capture = Capture()
        capture.feedDraft()
        val before = capture.source.snapshot
        val unrelated = Partial(2, "Another draft", CLOUD)
        assertNull(project(capture.id, before, before.copy(partials = mapOf(2 to unrelated))))
        assertNull(project(capture.id, before, before.copy(
            partials = mapOf(2 to unrelated), finals = before.finals + (1 to SECOND_RESULT),
        )))
    }

    private class Capture(
        val clock: TestTimeSource = TestTimeSource(),
        val source: RealtimeDictationDeliverySession = RealtimeDictationDeliverySession(timeSource = clock),
    ) {
        val observations = mutableListOf<String>()
        val handle = source.begin(object : RealtimeDictationDeliveryPort {
            override fun observe(handle: RealtimeDictationCoordinator.CaptureHandle, encodedJson: String): Boolean {
                observations += when {
                    "\"session.update\"" in encodedJson -> "session.update"
                    "\"session.finish\"" in encodedJson -> "session.finish"
                    else -> error("Unexpected encoded fixture")
                }
                return true
            }

            override fun closed(handle: RealtimeDictationCoordinator.CaptureHandle) {
                observations += "closed"
            }
        })
        val id = assertNotNull(source.snapshot.id)
        private val downstream = SpeechInputSession()
        private val downstreamId = assertNotNull(downstream.begin())
        val draft: Snapshot get() = downstream.state.value

        init { assertNotSame(id, downstreamId) }

        fun step(
            expected: SpeechInputEvent? = null,
            compareDrafts: Boolean = true,
            operation: Capture.() -> Unit,
        ) {
            val before = source.snapshot
            operation()
            val after = source.snapshot
            val event = project(id, before, after)
            assertEquals(expected, event)
            if (event != null) downstream.onEvent(downstreamId, event)
            if (compareDrafts) assertEquals(after.copy(id = downstreamId), draft)
        }

        fun frame(frame: String, expected: SpeechInputEvent? = null) = step(expected) {
            source.onFrame(handle, frame)
        }

        fun ready() {
            frame(CREATED)
            frame(UPDATED)
        }

        fun feedDraft() {
            ready()
            frame(FIRST_COMMIT)
            frame(preview("first", "First ", "draft"), Partial(0, "First draft", CLOUD))
            frame(FIRST_FINAL, FIRST_RESULT)
            frame(SECOND_COMMIT)
            frame(preview("second", "Second ", "draft"), SECOND_DRAFT)
        }

        fun cancelDownstream() { assertTrue(downstream.cancel(downstreamId)) }

        fun assertFailed(failure: Failed) {
            assertEquals(Snapshot(downstreamId, Phase.FAILED, finals = mapOf(0 to FIRST_RESULT), failure = failure), draft)
        }

        fun assertInert() {
            val terminal = source.snapshot
            frame(SECOND_FINAL)
            frame(FINISHED)
            step { source.stop(handle) }
            step { source.cancel(handle) }
            step { source.tick(handle) }
            assertSame(terminal, source.snapshot)
            // Even pairing a terminal before with a distinct historical active snapshot is rejected.
            assertNull(project(id, terminal, Snapshot(id, Phase.LISTENING, partials = mapOf(1 to SECOND_DRAFT))))
        }
    }

    private companion object {
        const val CREATED = """{"type":"session.created","session":{"id":"shared-wire"}}"""
        const val UPDATED = """{"type":"session.updated","session":{"id":"shared-wire"}}"""
        const val FIRST_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"first","previous_item_id":null}"""
        const val SECOND_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"second","previous_item_id":"first"}"""
        const val FIRST_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"first","content_index":0,"transcript":"First final."}"""
        const val SECOND_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"second","content_index":0,"transcript":"Second final."}"""
        const val FINISHED = """{"type":"session.finished"}"""
        val FIRST_RESULT = Final(0, "First final.", CLOUD)
        val SECOND_RESULT = Final(1, "Second final.", CLOUD)
        val SECOND_DRAFT = Partial(1, "Second draft", CLOUD)
        val INVALID = Failed("realtime_dictation_result_invalid")
        val STOPPED = Failed("realtime_dictation_stopped")

        fun project(id: SpeechInputSession.Id, before: Snapshot, after: Snapshot) =
            RealtimeDictationEventProjection.project(id, before, after)

        // Fixed JSON-safe synthetic values only.
        fun preview(item: String, text: String, stash: String) =
            """{"type":"conversation.item.input_audio_transcription.text","item_id":"$item","content_index":0,"text":"$text","stash":"$stash"}"""
    }
}
