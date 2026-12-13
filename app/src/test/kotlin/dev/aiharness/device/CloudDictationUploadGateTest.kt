package dev.aiharness.device

import dev.aiharness.device.CloudDictationUploadGate.CaptureIdentity
import dev.aiharness.device.CloudDictationUploadGate.ConfigurationIdentity
import dev.aiharness.device.CloudDictationUploadGate.DisplayedRecipient
import dev.aiharness.device.CloudDictationUploadGate.Recipient
import dev.aiharness.device.CloudDictationUploadGate.RouteKind
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudDictationUploadGateTest {
    private val gate = CloudDictationUploadGate()
    private val page = gate.activate("synthetic-chat")
    private val shown = DisplayedRecipient("synthetic-provider", RouteKind.MODEL, "synthetic-model", "https://asr.invalid")
    private val config = ConfigurationIdentity()
    private val target = Recipient(shown, config)

    @Test fun `only exact explicit consent arms the capture once`() {
        val proposal = assertNotNull(gate.propose(page, target))
        assertFalse(gate.admitAudioUpload(page, proposal.capture, target, 50))
        assertFalse(gate.confirm(page, proposal, shown.copy(provider = "another-provider")))
        assertFalse(gate.confirm(page, proposal, shown.copy(routeKind = RouteKind.FIXED_OPERATION)))
        assertFalse(gate.confirm(page, proposal, shown.copy(modelOrOperation = "another-model")))
        assertFalse(gate.confirm(page, proposal, shown.copy(origin = "https://other.invalid")))
        assertFalse(gate.admitAudioUpload(page, proposal.capture, target, 0))

        assertTrue(gate.confirm(page, proposal, shown.copy()))
        assertTrue(gate.admitAudioUpload(page, proposal.capture, Recipient(shown.copy(), config), 0))
        assertFalse(gate.confirm(page, proposal, shown))
        assertFalse(gate.admitAudioUpload(page, proposal.capture, target, 0))
        assertTrue(gate.admitAudioUpload(page, proposal.capture, target, 1))
    }

    @Test fun `each fresh handoff denies and revokes on an unknown or changed target`() {
        val fixed = shown.copy(routeKind = RouteKind.FIXED_OPERATION, modelOrOperation = "synthetic-operation")
        for ((pinned, actual) in listOf(
            target to null,
            target to Recipient(shown.copy(provider = "another-provider"), config),
            target to Recipient(shown.copy(modelOrOperation = "another-model"), config),
            target to Recipient(shown.copy(origin = "https://asr.invalid:8443"), config),
            target to Recipient(shown.copy(), ConfigurationIdentity()), // credential-only revision
            target to Recipient(shown.copy(), ConfigurationIdentity()), // full URL revision, same visible origin
            Recipient(fixed, config) to Recipient(fixed.copy(modelOrOperation = "another-operation"), config),
        )) {
            val proposal = assertNotNull(gate.propose(page, pinned))
            assertTrue(gate.confirm(page, proposal, pinned.display))
            assertTrue(gate.admitAudioUpload(page, proposal.capture, pinned.copy(), 0))
            assertFalse(gate.admitAudioUpload(page, proposal.capture, actual, 1))
            assertFalse(gate.admitAudioUpload(page, proposal.capture, pinned, 2))
            assertFalse(gate.confirm(page, proposal, pinned.display))
        }
    }

    @Test fun `unrelated or unknown capture cannot consume a current ordinal`() {
        val proposal = assertNotNull(gate.propose(page, target))
        assertTrue(gate.confirm(page, proposal, shown))
        assertFalse(gate.admitAudioUpload(page, null, target, 100))
        assertFalse(gate.admitAudioUpload(page, CaptureIdentity(), null, 100))
        assertTrue(gate.admitAudioUpload(page, proposal.capture, target, 0))
    }

    @Test fun `ordinal is non-negative strictly increasing and cannot wrap`() {
        val proposal = assertNotNull(gate.propose(page, target))
        assertTrue(gate.confirm(page, proposal, shown))
        assertFalse(gate.admitAudioUpload(page, proposal.capture, target, -1))
        assertTrue(gate.admitAudioUpload(page, proposal.capture, target, 4))
        assertFalse(gate.admitAudioUpload(page, proposal.capture, null, 4))
        assertFalse(gate.admitAudioUpload(page, proposal.capture, null, 3))
        assertTrue(gate.admitAudioUpload(page, proposal.capture, target, Long.MAX_VALUE))
        assertFalse(gate.admitAudioUpload(page, proposal.capture, target, Long.MAX_VALUE))
        assertFalse(gate.admitAudioUpload(page, proposal.capture, target, Long.MIN_VALUE))
    }

    @Test fun `equal proposal replacement invalidates old confirmation capture and stop`() {
        val old = assertNotNull(gate.propose(page, target))
        val replacement = assertNotNull(gate.propose(page, target.copy(display = shown.copy())))
        assertEquals(old.display, replacement.display)
        assertNotSame(old.capture, replacement.capture)
        assertFalse(gate.confirm(page, old, shown))
        assertFalse(gate.admitAudioUpload(page, replacement.capture, target, 0))
        assertTrue(gate.confirm(page, replacement, shown))
        gate.stop(page, old)
        assertFalse(gate.admitAudioUpload(page, old.capture, null, 100))
        assertTrue(gate.admitAudioUpload(page, replacement.capture, target, 0))
        val third = assertNotNull(gate.propose(page, target))
        assertFalse(gate.admitAudioUpload(page, replacement.capture, target, 1))
        assertFalse(gate.admitAudioUpload(page, third.capture, target, 0))
    }

    @Test fun `stop and cancel invalidate both armed and pending attempts irreversibly`() {
        val pending = assertNotNull(gate.propose(page, target))
        gate.stop(page, pending)
        assertFalse(gate.confirm(page, pending, shown))

        val armed = assertNotNull(gate.propose(page, target))
        assertTrue(gate.confirm(page, armed, shown))
        assertTrue(gate.admitAudioUpload(page, armed.capture, target, 0))
        gate.stop(page, armed)
        gate.stop(page, armed)
        assertFalse(gate.admitAudioUpload(page, armed.capture, target, 1))
        assertFalse(gate.confirm(page, armed, shown))
        val next = assertNotNull(gate.propose(page, target))
        assertFalse(gate.admitAudioUpload(page, next.capture, target, 0))
        assertTrue(gate.confirm(page, next, shown))
        assertFalse(gate.admitAudioUpload(page, armed.capture, target, 100))
        assertTrue(gate.admitAudioUpload(page, next.capture, target, 0))
    }

    @Test fun `switch leave and same chat reentry invalidate previous activation`() {
        val old = assertNotNull(gate.propose(page, target))
        assertTrue(gate.confirm(page, old, shown))
        val other = gate.activate("other-synthetic-chat")
        assertFalse(gate.admitAudioUpload(page, old.capture, target, 0))
        val pending = assertNotNull(gate.propose(other, target))
        gate.leave(other)
        assertFalse(gate.confirm(other, pending, shown))
        assertNull(gate.propose(other, target))

        val reopened = gate.activate(page.chatId)
        val replacement = assertNotNull(gate.propose(reopened, target))
        assertEquals(page.chatId, reopened.chatId)
        assertNotSame(page, reopened)
        assertFalse(gate.confirm(reopened, old, shown))
        assertFalse(gate.confirm(page, replacement, shown))
        assertFalse(gate.admitAudioUpload(reopened, replacement.capture, target, 0))
        assertNull(gate.propose(page, null))
        gate.leave(page)
        assertTrue(gate.confirm(reopened, replacement, shown))
        assertFalse(gate.admitAudioUpload(page, replacement.capture, null, 100))
        assertTrue(gate.admitAudioUpload(reopened, replacement.capture, target, 0))
    }

    @Test fun `unknown proposal cannot preserve prior consent`() {
        val old = assertNotNull(gate.propose(page, target))
        assertTrue(gate.confirm(page, old, shown))
        assertNull(gate.propose(page, null))
        assertFalse(gate.confirm(page, old, shown))
        assertFalse(gate.admitAudioUpload(page, old.capture, target, 0))
    }

    @Test fun `display accepts an origin only not full request URL components`() {
        for (notOrigin in listOf("/asr", "https://asr.invalid/asr", "https://asr.invalid?x=y",
            "https://asr.invalid#x", "https://placeholder@asr.invalid", "file://asr.invalid")) {
            assertFailsWith<IllegalArgumentException> { shown.copy(origin = notOrigin) }
        }
    }
}
