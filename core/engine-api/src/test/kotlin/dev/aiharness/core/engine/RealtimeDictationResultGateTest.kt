package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationResultGate.Inbound.AbnormalEof
import dev.aiharness.core.engine.RealtimeDictationResultGate.Inbound.CleanEnd
import dev.aiharness.core.engine.RealtimeDictationResultGate.Inbound.Final
import dev.aiharness.core.engine.RealtimeDictationResultGate.Inbound.Partial
import dev.aiharness.core.engine.RealtimeDictationResultGate.Inbound.SourceFailure
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import dev.aiharness.core.engine.SpeechInputSession.Phase
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class RealtimeDictationResultGateTest {
    @Test
    fun `replacement partials and explicit finals bridge to the existing draft reducer`() {
        val source = Source()
        val session = SpeechInputSession()
        val id = assertNotNull(session.begin())
        fun deliver(inbound: RealtimeDictationResultGate.Inbound) {
            session.onEvent(id, assertNotNull(source.emit(inbound)))
        }

        deliver(Partial(0, "first guess"))
        deliver(Partial(0, "revised"))
        assertEquals(mapOf(0 to SpeechInputEvent.Partial(0, "revised", CLOUD)), session.state.value.partials)
        assertTrue(session.state.value.finals.isEmpty())
        deliver(Partial(0, ""))
        assertTrue(session.state.value.partials.isEmpty())
        deliver(Partial(0, "last guess"))
        deliver(Final(0, "first sentence"))
        assertTrue(session.state.value.partials.isEmpty())
        deliver(Final(1, "second sentence")) // No partial required.
        assertEquals(Phase.LISTENING, session.state.value.phase)
        deliver(CleanEnd)

        val completed = session.state.value
        assertEquals(Phase.COMPLETED, completed.phase)
        assertEquals(
            mapOf(0 to SpeechInputEvent.Final(0, "first sentence", CLOUD),
                1 to SpeechInputEvent.Final(1, "second sentence", CLOUD)),
            completed.finals,
        )
        assertTrue(completed.partials.isEmpty())
        assertNull(source.emit(Final(2, "late")))
        assertNull(source.emit(CleanEnd))
        assertNull(source.emit(SourceFailure))
    }

    @Test
    fun `exact replays do not disturb the current partial but conflicting finals fail closed`() {
        val source = Source()
        assertEquals(SpeechInputEvent.Final(0, "stable", CLOUD), source.emit(Final(0, "stable")))
        val draft = Partial(1, "draft")
        assertNotNull(source.emit(draft))
        assertNull(source.emit(draft))
        assertNull(source.emit(Final(0, "stable")))
        assertNull(source.emit(draft))
        assertEquals(invalid, source.emit(Final(0, "conflict")))
        assertNull(source.emit(Final(1, "late")))
        assertNull(source.emit(CleanEnd))
    }

    @Test
    fun `old and foreign generations are rejected before validating input`() {
        val gate = RealtimeDictationResultGate()
        val old = Source(gate)
        val foreign = Source().token
        assertNotNull(old.emit(Partial(0, "old draft")))
        assertNull(gate.onResult(foreign, Final(Int.MAX_VALUE, "not ours")))
        assertFalse(gate.revoke(foreign))
        assertNotNull(old.emit(Final(0, "old final")))
        assertTrue(gate.revoke(old.token))
        assertFalse(gate.revoke(old.token))
        assertNull(old.emit(CleanEnd))
        assertNull(old.emit(Final(1, "late")))

        val replacement = Source(gate)
        repeat(257) {
            assertNull(old.emit(Partial(-1, "stale")))
        }
        assertNull(old.emit(SourceFailure))
        assertNull(old.emit(CleanEnd))
        assertFalse(gate.revoke(old.token))
        assertEquals(SpeechInputEvent.Final(0, "new capture", CLOUD), replacement.emit(Final(0, "new capture")))
        assertEquals(SpeechInputEvent.Completed, replacement.emit(CleanEnd))
    }

    @Test
    fun `replacement revokes even an open capture with acknowledged content`() {
        val gate = RealtimeDictationResultGate()
        val old = Source(gate)
        assertNotNull(old.emit(Final(0, "old final")))
        val replacement = Source(gate)
        assertNull(old.emit(CleanEnd))
        assertNull(old.emit(Partial(1, "late")))
        assertEquals(invalid, replacement.emit(CleanEnd)) // Does not inherit the old final.
    }

    @Test
    fun `negative indices and gaps fail closed whether partial or final`() {
        for (event in listOf(Partial(-1, "negative"), Final(-1, "negative"), Partial(1, "gap"), Final(1, "gap"))) {
            val source = Source()
            assertEquals(invalid, source.emit(event), "Rejected $event")
            assertNull(source.emit(Final(0, "late")))
        }
        val source = Source()
        assertNotNull(source.emit(Partial(0, "pending")))
        assertEquals(invalid, source.emit(Final(1, "skipped pending index")))
    }

    @Test
    fun `a partial cannot reopen a finalized index`() {
        val source = Source()
        assertNotNull(source.emit(Final(0, "frozen")))
        assertEquals(invalid, source.emit(Partial(0, "frozen")))
        assertNull(source.emit(CleanEnd))
    }

    @Test
    fun `clean end without fully finalized content and blank finals fail`() {
        for (prefix in listOf(emptyList(), listOf(Partial(0, "partial only")),
            listOf(Final(0, "prefix"), Partial(1, "unresolved")),
            listOf(Final(0, "prefix"), Partial(1, "")))) {
            val source = Source()
            prefix.forEach { assertNotNull(source.emit(it)) }
            assertEquals(invalid, source.emit(CleanEnd))
            assertNull(source.emit(Final(0, "late")))
        }
        for (text in listOf("", " \t")) {
            assertEquals(invalid, Source().emit(Final(0, text)))
        }
    }

    @Test
    fun `abnormal EOF after a finalized prefix cannot complete the capture`() {
        val source = Source()
        assertNotNull(source.emit(Final(0, "acknowledged prefix")))
        assertEquals(invalid, source.emit(AbnormalEof))
        assertNull(source.emit(CleanEnd))
    }

    @Test
    fun `source failure clears the draft without promoting it or rewriting an acknowledged final`() {
        val source = Source()
        val session = SpeechInputSession()
        val id = assertNotNull(session.begin())
        session.onEvent(id, assertNotNull(source.emit(Final(0, "acknowledged"))))
        session.onEvent(id, assertNotNull(source.emit(Partial(1, "abandoned"))))
        session.onEvent(id, assertNotNull(source.emit(SourceFailure)))

        val failed = session.state.value
        assertEquals(Phase.FAILED, failed.phase)
        assertEquals(invalid, failed.failure)
        assertTrue(failed.partials.isEmpty())
        assertEquals(mapOf(0 to SpeechInputEvent.Final(0, "acknowledged", CLOUD)), failed.finals)
        assertNull(source.emit(Final(1, "late")))
        assertNull(source.emit(CleanEnd))
    }

    @Test
    fun `per event limit is inclusive and counts UTF-16 code units`() {
        val text = "𐐀".repeat(512)
        val source = Source()
        assertEquals(SpeechInputEvent.Partial(0, text, CLOUD), source.emit(Partial(0, text)))
        assertEquals(SpeechInputEvent.Final(0, text, CLOUD), source.emit(Final(0, text)))
        assertEquals(SpeechInputEvent.Completed, source.emit(CleanEnd))
        assertEquals(invalid, Source().emit(Partial(0, text + "x")))
        assertEquals(invalid, Source().emit(Final(0, text + "x")))
    }

    @Test
    fun `up to 32 indices and 4096 final units can complete but neither limit may be exceeded`() {
        fun filledIndices() = Source().also { source ->
            repeat(32) { assertNotNull(source.emit(Final(it, "x"))) }
        }
        fun filledText() = Source().also { source ->
            repeat(4) { assertNotNull(source.emit(Final(it, "x".repeat(1_024)))) }
        }
        assertEquals(SpeechInputEvent.Completed, filledIndices().emit(CleanEnd))
        assertEquals(invalid, filledIndices().emit(Partial(32, "too many")))
        assertEquals(invalid, filledIndices().emit(Final(32, "too many")))
        assertEquals(SpeechInputEvent.Completed, filledText().emit(CleanEnd))
        assertEquals(invalid, filledText().emit(Final(4, "x")))
    }

    @Test
    fun `update budget includes duplicates but leaves room for a terminal`() {
        fun filledBudget() = Source().also { source ->
            val final = Final(0, "x")
            assertNotNull(source.emit(final))
            repeat(255) { assertNull(source.emit(final)) }
        }
        assertEquals(SpeechInputEvent.Completed, filledBudget().emit(CleanEnd))
        val exhausted = filledBudget()
        assertEquals(invalid, exhausted.emit(Final(0, "x")))
        assertNull(exhausted.emit(CleanEnd))
    }

    private class Source(private val gate: RealtimeDictationResultGate = RealtimeDictationResultGate()) {
        val token = gate.begin()

        fun emit(inbound: RealtimeDictationResultGate.Inbound) = gate.onResult(token, inbound)
    }

    private val invalid = SpeechInputEvent.Failed("realtime_dictation_result_invalid")
}
