package dev.aiharness.feature.chat

import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingActionLimits
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MeetingActionReviewGateTest {
    private val quote = "Draft the sample summary."
    private val meeting = MeetingView("synthetic-meeting", "Synthetic meeting", "$quote\nNo date set.", "")
    private val original = snapshot()
    private val gate = MeetingActionReviewGate()
    private val activation = gate.activate("synthetic-chat")

    @Test
    fun `matching current scope and fresh snapshot return read-only proposals once`() {
        val request = begin()
        val result = assertNotNull(complete(request, current = snapshot(meeting.copy(title = "New title"))))
        val proposal = result.candidates.single()
        assertEquals(original.source, result.source)
        assertEquals(MeetingActionKind.TODO, proposal.kind)
        assertEquals("Draft summary", proposal.title)
        assertNull(proposal.timeText)
        assertEquals(quote, proposal.evidence.single().quote)
        assertFailsWith<UnsupportedOperationException> { (proposal.evidence as MutableList).clear() }
        assertFailsWith<UnsupportedOperationException> { (proposal.uncertainties as MutableList).clear() }
        assertFailsWith<UnsupportedOperationException> { (result.candidates as MutableList).clear() }
        assertNull(complete(request))
    }

    @Test
    fun `malformed or non-strict responses never publish and consume the request`() {
        val valid = response()
        listOf(valid.dropLast(1), "```json\n$valid\n```", valid.replace("\"version\":1", "\"version\":1,\"version\":1"))
            .forEach { invalid ->
                val request = begin()
                assertNull(complete(request, raw = invalid))
                assertNull(complete(request, raw = valid))
            }
    }

    @Test
    fun `wrong evidence rejects the entire response despite a valid first proposal`() {
        val request = begin()
        assertNull(complete(request, raw = response(items = listOf(candidate(), candidate(quote = "x".repeat(quote.length))))))
        assertNotNull(complete(begin()))
    }

    @Test
    fun `parser bounds are enforced without truncation`() {
        val item = candidate()
        val maximum = List(MeetingActionLimits.MAX_CANDIDATES) { item }
        assertEquals(maximum.size, assertNotNull(complete(begin(), raw = response(items = maximum))).candidates.size)
        assertNull(complete(begin(), raw = response(items = maximum + item)))
    }

    @Test
    fun `same text and digest in a different meeting cannot replace original binding`() {
        val other = snapshot(meeting.copy(id = "other-synthetic-meeting"))
        assertEquals(original.source.transcriptSha256, other.source.transcriptSha256)
        // Even a well-formed result for the replacement cannot satisfy the old request.
        assertNull(complete(begin(), current = other, raw = response(other)))
        assertNull(complete(begin(), raw = response(other)))
    }

    @Test
    fun `same length transcript edit outside the quote invalidates even valid replacement evidence`() {
        val changed = snapshot(meeting.copy(transcript = "$quote\nNo date yet."))
        val request = begin()
        assertNull(complete(request, current = changed, raw = response(changed)))
        // Later restoration of the old text cannot revive the rejected request.
        assertNull(complete(request))
    }

    @Test
    fun `missing current snapshot rejects and cannot be replayed after it returns`() {
        val request = begin()
        assertNull(complete(request, current = null))
        assertNull(complete(request))
    }

    @Test
    fun `same snapshot and raw response cannot carry an old request into another chat`() {
        val old = begin()
        val otherChat = gate.activate("other-synthetic-chat")
        val current = begin(otherChat)
        assertNull(complete(old, page = otherChat))
        assertNull(complete(old, page = activation))
        assertNotNull(complete(current, page = otherChat))
    }

    @Test
    fun `completion requires the currently supplied activation even before exit cleanup`() {
        val request = begin()
        assertNull(complete(request, page = null))
        assertNull(complete(request))
    }

    @Test
    fun `cancelled requests and delayed cancels cannot affect a later request`() {
        val cancelled = begin()
        gate.cancel(cancelled)
        assertNull(complete(cancelled))
        val next = begin()
        gate.cancel(cancelled)
        assertNull(complete(cancelled))
        assertNotNull(complete(next))
    }

    @Test
    fun `superseded requests cannot publish or consume their replacements`() {
        val old = begin()
        val next = begin()
        assertNull(complete(old))
        assertNotNull(complete(next))
    }

    @Test
    fun `re-entering the same chat invalidates old activation and request handles`() {
        val old = begin()
        gate.deactivate(activation)
        assertNull(complete(old))
        assertNull(gate.begin(activation, original))
        val reopened = gate.activate(activation.sessionId)
        val fresh = begin(reopened)
        gate.deactivate(activation) // Delayed disposal of the old page.
        assertNull(gate.begin(activation, original))
        assertNull(complete(old, page = reopened))
        assertNotNull(complete(fresh, page = reopened))
    }

    private fun snapshot(view: MeetingView = meeting) = MeetingTranscriptSnapshot.capture(view)

    private fun begin(page: MeetingActionReviewGate.Activation = activation) =
        assertNotNull(gate.begin(page, original))

    private fun complete(
        request: MeetingActionReviewGate.Request,
        page: MeetingActionReviewGate.Activation? = activation,
        current: MeetingTranscriptSnapshot? = snapshot(),
        raw: String = response(),
    ) = gate.complete(request, page, current, raw)

    private fun response(
        binding: MeetingTranscriptSnapshot = original,
        items: List<String> = listOf(candidate()),
    ) = """{"version":1,"source":{"meetingId":"${binding.source.meetingId}","transcriptSha256":"${binding.source.transcriptSha256}"},"candidates":[${items.joinToString(",")}]}"""

    private fun candidate(quote: String = this.quote) =
        """{"kind":"todo","title":"Draft summary","assigneeText":null,"timeText":null,"uncertainties":["No date set"],"evidence":[{"startUtf16":0,"endUtf16":${quote.length},"quote":"$quote"}]}"""
}
