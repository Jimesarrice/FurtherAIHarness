package dev.aiharness.device

import dev.aiharness.device.CloudDictationRecipientBinding.CredentialIdentity
import dev.aiharness.device.CloudDictationRecipientBinding.EffectiveRequest
import dev.aiharness.device.CloudDictationUploadGate.RouteKind
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CloudDictationRecipientBindingTest {
    private val binding = CloudDictationRecipientBinding()
    private val request = EffectiveRequest(
        providerId = "synthetic-id",
        providerLabel = "Synthetic Provider",
        routeKind = RouteKind.MODEL,
        modelOrOperation = "synthetic/model-a",
        requestUrl = "https://asr.invalid/v1/audio/transcriptions",
        credentialIdentity = CredentialIdentity(),
        routeDiscriminator = "synthetic-multipart-v1",
    )

    @Test fun `equal fresh snapshots keep the same configuration identity`() {
        val original = assertNotNull(binding.observe(request))
        val reread = assertNotNull(binding.observe(request.copy()))
        assertEquals(original, reread)
        assertSame(original.configuration, reread.configuration)
        val independent = assertNotNull(CloudDictationRecipientBinding().observe(request))
        assertNotSame(original.configuration, independent.configuration)
    }

    @Test fun `same display origin never substitutes for the exact URL`() {
        val original = assertNotNull(binding.observe(request))
        val anotherPath = assertNotNull(binding.observe(request.copy(requestUrl = "https://asr.invalid/private-path")))
        val encodedPath = assertNotNull(binding.observe(request.copy(requestUrl = "https://asr.invalid/%70rivate-path")))
        val displayEquivalent = assertNotNull(binding.observe(request.copy(
            requestUrl = "HTTPS://ASR.INVALID:443/%70rivate-path",
        )))
        for (result in listOf(anotherPath, encodedPath, displayEquivalent)) {
            assertEquals(original.display, result.display)
            assertFalse(result.toString().contains("private-path"))
        }
        assertEquals(4, listOf(original, anotherPath, encodedPath, displayEquivalent).map { it.configuration }.toSet().size)
        val otherPort = assertNotNull(binding.observe(request.copy(requestUrl = "https://asr.invalid:8443/private-path")))
        assertEquals("https://asr.invalid:8443", otherPort.display.origin)
        assertEquals("EffectiveRequest(redacted)", request.copy(requestUrl = "https://asr.invalid/private-path").toString())
    }

    @Test fun `provider model operation endpoint and discriminator changes rotate identity`() {
        val fixed = request.copy(routeKind = RouteKind.FIXED_OPERATION, modelOrOperation = "asr")
        for ((before, after) in listOf(
            request to request.copy(providerId = "other-id"),
            request to request.copy(providerLabel = "Other Provider"),
            request to request.copy(modelOrOperation = "synthetic/model-b"),
            request to request.copy(routeKind = RouteKind.FIXED_OPERATION),
            fixed to fixed.copy(modelOrOperation = "other-asr"),
            request to request.copy(requestUrl = "https://other.invalid/v1/audio/transcriptions"),
            request to request.copy(routeDiscriminator = "synthetic-multipart-v2"),
        )) {
            val original = assertNotNull(binding.observe(before))
            val replacement = assertNotNull(binding.observe(after))
            assertNotSame(original.configuration, replacement.configuration)
        }
    }

    @Test fun `unsafe or ambiguous request URLs are unknown recipients`() {
        for (url in listOf(
            "https://synthetic-user:synthetic-secret@asr.invalid/route",
            "https://asr.invalid/route?synthetic-parameter",
            "https://asr.invalid/route?",
            "https://asr.invalid/route#synthetic-fragment",
            "https://asr.invalid/route#",
            "http://asr.invalid/route",
            "https://asr.invalid:/route",
            "https://asr.invalid:0/route",
            "https://asr.invalid:65536/route",
            "https://asr.invalid\\other.invalid/route",
            "https://asr%2einvalid/route",
            "https:///route",
            "/relative/route",
        )) {
            assertNull(binding.observe(request.copy(requestUrl = url)))
        }
    }

    @Test fun `missing identifiers and unsafe display labels are rejected`() {
        for (invalid in listOf(
            request.copy(providerId = " "),
            request.copy(routeDiscriminator = ""),
            request.copy(providerLabel = ""),
            request.copy(providerLabel = "provider@asr.invalid"),
            request.copy(providerLabel = "trusted\u202Esender"),
            request.copy(modelOrOperation = ""),
            request.copy(modelOrOperation = "https://asr.invalid/secret-path"),
            request.copy(modelOrOperation = "model?synthetic-parameter"),
            request.copy(modelOrOperation = "model#synthetic-fragment"),
        )) {
            assertNull(binding.observe(invalid))
        }
    }

    @Test fun `null and invalid observations each clear the prior binding`() {
        for (unknown in listOf(null, request.copy(requestUrl = "https://asr.invalid/?parameter"))) {
            val original = assertNotNull(binding.observe(request))
            assertNull(binding.observe(unknown))
            val recovered = assertNotNull(binding.observe(request.copy()))
            assertEquals(original.display, recovered.display)
            assertNotSame(original.configuration, recovered.configuration)
        }
    }

    @Test fun `gate admits an unchanged reread but not a same display replacement`() {
        for (replacement in listOf(
            request.copy(requestUrl = "https://asr.invalid/other-asr"),
            request.copy(credentialIdentity = CredentialIdentity()),
        )) {
            val gate = CloudDictationUploadGate()
            val page = gate.activate("synthetic-chat")
            val original = assertNotNull(binding.observe(request))
            val proposal = assertNotNull(gate.propose(page, original))
            assertTrue(gate.confirm(page, proposal, original.display))
            assertTrue(gate.admitAudioUpload(page, proposal.capture, binding.observe(request.copy()), 0))
            val actual = assertNotNull(binding.observe(replacement))
            assertEquals(original.display, actual.display)
            assertNotSame(original.configuration, actual.configuration)
            assertFalse(gate.admitAudioUpload(page, proposal.capture, actual, 1))
            assertFalse(gate.admitAudioUpload(page, proposal.capture, original, 2))
        }
    }

    @Test fun `observed rollback cannot revive consent even if gate never saw the intermediate state`() {
        val gate = CloudDictationUploadGate()
        val page = gate.activate("synthetic-chat")
        val original = assertNotNull(binding.observe(request))
        val proposal = assertNotNull(gate.propose(page, original))
        assertTrue(gate.confirm(page, proposal, original.display))
        val intermediate = assertNotNull(binding.observe(request.copy(credentialIdentity = CredentialIdentity())))
        val rollback = assertNotNull(binding.observe(request.copy()))
        assertEquals(original.display, rollback.display)
        assertEquals(3, listOf(original, intermediate, rollback).map { it.configuration }.toSet().size)
        assertFalse(gate.admitAudioUpload(page, proposal.capture, rollback, 0))
    }
}
