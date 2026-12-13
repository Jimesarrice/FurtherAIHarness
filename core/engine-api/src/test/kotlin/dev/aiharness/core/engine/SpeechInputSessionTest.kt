package dev.aiharness.core.engine

import dev.aiharness.core.engine.SpeechInputEvent.Completed
import dev.aiharness.core.engine.SpeechInputEvent.Failed
import dev.aiharness.core.engine.SpeechInputEvent.Final
import dev.aiharness.core.engine.SpeechInputEvent.Partial
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_QWEN
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_STREAMING
import dev.aiharness.core.engine.SpeechInputRoute.SYSTEM_ON_DEVICE
import dev.aiharness.core.engine.SpeechInputSession.Phase
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class SpeechInputSessionTest {
    @Test
    fun `a partial replaces the whole hypothesis and a final freezes just that sentence`() {
        val session = SpeechInputSession()
        val id = assertNotNull(session.begin())
        session.onEvent(id, Partial(0, "draft one", LOCAL_STREAMING))
        val revised = Partial(0, "revised", LOCAL_STREAMING)
        session.onEvent(id, revised)
        assertEquals(mapOf(0 to revised), session.state.value.partials)

        val nextDraft = Partial(1, "next sentence", LOCAL_STREAMING)
        session.onEvent(id, nextDraft)
        val final = Final(0, "corrected sentence", LOCAL_QWEN)
        session.onEvent(id, final)
        session.onEvent(id, Partial(0, "too late", LOCAL_STREAMING))
        session.onEvent(id, Final(0, "duplicate", LOCAL_STREAMING))
        assertEquals(mapOf(0 to final), session.state.value.finals)
        assertEquals(mapOf(1 to nextDraft), session.state.value.partials)
        session.onEvent(id, Partial(1, "", LOCAL_STREAMING))
        assertTrue(session.state.value.partials.isEmpty())
    }

    @Test
    fun `stop waits in stopping for in flight finals and then completes without promoting drafts`() {
        val session = SpeechInputSession()
        val id = assertNotNull(session.begin())
        session.onEvent(id, Partial(0, "draft", SYSTEM_ON_DEVICE))
        assertTrue(session.requestStop(id))
        assertFalse(session.requestStop(id))
        assertEquals(Phase.STOPPING, session.state.value.phase)
        assertTrue(session.state.value.finals.isEmpty())

        val final = Final(0, "sentence", SYSTEM_ON_DEVICE)
        session.onEvent(id, final)
        session.onEvent(id, Partial(1, "unfinished", SYSTEM_ON_DEVICE))
        assertEquals(Phase.STOPPING, session.state.value.phase)
        session.onEvent(id, Completed)
        val completed = session.state.value
        assertEquals(Phase.COMPLETED, completed.phase)
        assertEquals(mapOf(0 to final), completed.finals)
        assertTrue(completed.partials.isEmpty())
        session.onEvent(id, Final(1, "late", SYSTEM_ON_DEVICE))
        session.onEvent(id, Failed("late_failure"))
        assertEquals(completed, session.state.value)
    }

    @Test
    fun `cancel while stopping discards even earlier finals and suppresses queued events`() {
        val session = SpeechInputSession()
        val id = assertNotNull(session.begin())
        session.onEvent(id, Final(0, "earlier", LOCAL_QWEN))
        session.onEvent(id, Partial(1, "draft", LOCAL_STREAMING))
        assertTrue(session.requestStop(id))
        assertTrue(session.cancel(id))
        assertFalse(session.cancel(id))
        session.onEvent(id, Final(1, "late", LOCAL_QWEN))
        session.onEvent(id, Completed)
        val cancelled = session.state.value
        assertEquals(Phase.CANCELLED, cancelled.phase)
        assertTrue(cancelled.partials.isEmpty())
        assertTrue(cancelled.finals.isEmpty())
        assertNull(cancelled.failure)
    }

    @Test
    fun `reentry is rejected until termination and old actions cannot touch a restarted session`() {
        val session = SpeechInputSession()
        val old = assertNotNull(session.begin())
        val oldDraft = Partial(0, "old draft", SYSTEM_ON_DEVICE)
        session.onEvent(old, oldDraft)
        assertNull(session.begin())
        assertEquals(mapOf(0 to oldDraft), session.state.value.partials)
        assertTrue(session.requestStop(old))
        assertNull(session.begin())
        assertTrue(session.cancel(old))

        val new = assertNotNull(session.begin())
        val newDraft = Partial(0, "new draft", LOCAL_STREAMING)
        session.onEvent(new, newDraft)
        val beforeOldCallbacks = session.state.value
        session.onEvent(old, Partial(0, "late old draft", SYSTEM_ON_DEVICE))
        session.onEvent(old, Final(0, "late old final", SYSTEM_ON_DEVICE))
        session.onEvent(old, Completed)
        session.onEvent(old, Failed("late_old_failure"))
        assertFalse(session.requestStop(old))
        assertFalse(session.cancel(old))
        assertEquals(beforeOldCallbacks, session.state.value)

        val final = Final(0, "new final", LOCAL_QWEN)
        session.onEvent(new, final)
        session.onEvent(new, Completed)
        assertEquals(Phase.COMPLETED, session.state.value.phase)
        assertEquals(mapOf(0 to final), session.state.value.finals)
    }

    @Test
    fun `failure is terminal but preserves accepted finals for explicit draft recovery`() {
        val session = SpeechInputSession()
        val id = assertNotNull(session.begin())
        val final = Final(0, "first sentence", SYSTEM_ON_DEVICE)
        session.onEvent(id, final)
        session.onEvent(id, Partial(1, "draft", SYSTEM_ON_DEVICE))
        assertTrue(session.requestStop(id))
        val error = Failed("not_available")
        session.onEvent(id, error)
        val failed = session.state.value
        assertEquals(Phase.FAILED, failed.phase)
        assertEquals(error, failed.failure)
        assertTrue(failed.partials.isEmpty())
        assertEquals(mapOf(0 to final), failed.finals)
        session.onEvent(id, Completed)
        assertEquals(failed, session.state.value)

        val restart = assertNotNull(session.begin())
        assertEquals(restart, session.state.value.id)
        assertEquals(Phase.LISTENING, session.state.value.phase)
        assertNull(session.state.value.failure)
        assertTrue(session.state.value.finals.isEmpty())
    }
}
