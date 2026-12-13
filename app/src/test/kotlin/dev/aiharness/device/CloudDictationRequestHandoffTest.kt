package dev.aiharness.device

import dev.aiharness.device.CloudDictationRecipientBinding.CredentialIdentity
import dev.aiharness.device.CloudDictationRecipientBinding.EffectiveRequest
import dev.aiharness.device.CloudDictationRequestHandoff.BoundTransport
import dev.aiharness.device.CloudDictationRequestHandoff.ResolvedRequest
import dev.aiharness.device.CloudDictationRequestHandoff.Result
import dev.aiharness.device.CloudDictationUploadGate.Activation
import dev.aiharness.device.CloudDictationUploadGate.CaptureIdentity
import dev.aiharness.device.CloudDictationUploadGate.RouteKind
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CloudDictationRequestHandoffTest {
    @Test fun `one handoff uses the exact freshly bound fake transport once`() = runTest {
        val f = Fixture()
        val proposal = f.arm()
        val fresh = f.request.copy()
        f.resolve = {
            f.resolved(fresh) { target, bytes ->
                assertSame(fresh, target)
                assertSame(f.pcm, bytes)
                "synthetic result"
            }
        }

        assertEquals(Result.Delivered("synthetic result"), f.send(proposal.capture))
        assertEquals(Result.Rejected, f.send(proposal.capture))
        assertEquals(1, f.refreshes)
        assertEquals(1, f.transmits)
    }

    @Test fun `no consent rejects without even refreshing the target`() = runTest {
        val f = Fixture()
        val proposal = assertNotNull(f.seam.propose(f.page, f.request))
        assertEquals(Result.Rejected, f.send(proposal.capture))
        assertEquals(0, f.refreshes)
        assertEquals(0, f.transmits)
        assertTrue(f.seam.confirm(f.page, proposal, proposal.display))
        assertEquals(Result.Delivered("fake"), f.send(proposal.capture))
    }

    @Test fun `wrong or obsolete activation and capture cannot disturb the current attempt`() = runTest {
        val f = Fixture()
        val old = f.arm()
        val replacement = f.seam.activate(f.page.chatId)
        val current = f.arm(replacement)
        assertNull(f.seam.propose(f.page, null))
        f.seam.leave(f.page)
        f.seam.stop(replacement, old)
        assertEquals(Result.Rejected, f.send(old.capture))
        assertEquals(Result.Rejected, f.send(current.capture))
        assertEquals(Result.Rejected, f.send(old.capture, page = replacement))
        assertEquals(Result.Rejected, f.send(CaptureIdentity(), page = replacement))
        assertEquals(0, f.refreshes)
        assertEquals(0, f.transmits)
        assertEquals(Result.Delivered("fake"), f.send(current.capture, page = replacement))
    }

    @Test fun `effective changes including same origin revoke without transmitting`() = runTest {
        val base = Fixture().request
        for (change in listOf(
            base.copy(requestUrl = "https://asr.invalid/different-path"),
            base.copy(credentialIdentity = CredentialIdentity()),
            base.copy(routeDiscriminator = "synthetic-other-format"),
            base.copy(modelOrOperation = "synthetic-other-model"),
            base.copy(requestUrl = "https://other.invalid/asr"),
        )) {
            val f = Fixture(base)
            val proposal = f.arm()
            f.resolve = { f.resolved(change) }
            assertEquals(Result.Rejected, f.send(proposal.capture))
            f.resolve = { f.resolved(base.copy()) }
            assertEquals(Result.Rejected, f.send(proposal.capture, ordinal = 1))
            assertEquals(1, f.refreshes)
            assertEquals(0, f.transmits)
        }
    }

    @Test fun `unavailable invalid mismatched or failed refresh cannot fall back`() = runTest {
        val resolvers: List<Fixture.() -> ResolvedRequest?> = listOf(
            { null },
            { resolved(request.copy(requestUrl = "http://asr.invalid/asr")) },
            { resolved(request.copy(), target = request.copy(requestUrl = "https://asr.invalid/substitute")) },
            { error("synthetic resolver failure") },
        )
        for (resolver in resolvers) {
            val f = Fixture()
            val proposal = f.arm()
            f.resolve = { f.resolver() }
            assertEquals(Result.Rejected, f.send(proposal.capture))
            f.resolve = { f.resolved() }
            assertEquals(Result.Rejected, f.send(proposal.capture, ordinal = 1))
            assertEquals(1, f.refreshes)
            assertEquals(0, f.transmits)
        }
    }

    @Test fun `PCM bound requires whole sample pairs and permits exactly ten seconds`() = runTest {
        val f = Fixture()
        val capture = f.arm().capture
        for (size in listOf(0, 1, 3, 320_001, 320_002)) {
            assertEquals(Result.Rejected, f.send(capture, bytes = ByteArray(size)))
        }
        assertEquals(0, f.refreshes)
        assertEquals(0, f.transmits)
        assertEquals(Result.Delivered("fake"), f.send(capture, bytes = ByteArray(320_000)))
        assertEquals(1, f.transmits)
    }

    @Test fun `a competing call while resolving is rejected not queued`() = runTest {
        val f = Fixture()
        val capture = f.arm().capture
        val release = CompletableDeferred<Unit>()
        f.resolve = { release.await(); f.resolved() }
        var result: Result? = null
        val running = launch(start = CoroutineStart.UNDISPATCHED) { result = f.send(capture) }
        assertEquals(1, f.refreshes)
        assertEquals(Result.Rejected, f.send(capture, ordinal = 1))
        assertEquals(1, f.refreshes)
        assertEquals(0, f.transmits)
        release.complete(Unit)
        running.join()
        assertEquals(Result.Delivered("fake"), result)
        assertEquals(1, f.transmits)
        // Busy rejection didn't consume an ordinal or schedule any delivery.
        assertEquals(Result.Delivered("fake"), f.send(capture, ordinal = 1))
        assertEquals(2, f.transmits)
    }

    @Test fun `a competing call while transmitting is rejected not queued`() = runTest {
        val f = Fixture()
        val capture = f.arm().capture
        val release = CompletableDeferred<Unit>()
        f.resolve = { f.resolved { _, _ -> release.await(); "sent once" } }
        var result: Result? = null
        val running = launch(start = CoroutineStart.UNDISPATCHED) { result = f.send(capture, ordinal = 7) }
        assertEquals(1, f.transmits)
        assertEquals(Result.Rejected, f.send(capture, ordinal = 7))
        assertEquals(Result.Rejected, f.send(capture, ordinal = 8))
        assertEquals(1, f.refreshes)
        release.complete(Unit)
        running.join()
        assertEquals(Result.Delivered("sent once"), result)
        assertEquals(1, f.transmits)
    }

    @Test fun `invalidated resolver that resumes cannot transmit or poison replacement`() = runTest {
        val f = Fixture()
        val proposal = f.arm()
        val release = CompletableDeferred<Unit>()
        f.resolve = {
            withContext(NonCancellable) { release.await() }
            f.resolved(f.request.copy(requestUrl = "https://other.invalid/asr"))
        }
        var result: Result? = null
        val running = launch(start = CoroutineStart.UNDISPATCHED) { result = f.send(proposal.capture) }
        assertEquals(1, f.refreshes)
        val replacement = f.arm()
        release.complete(Unit)
        running.join()
        assertTrue(running.isCancelled)
        assertNull(result)
        assertEquals(0, f.transmits)
        f.resolve = { f.resolved() }
        assertEquals(Result.Delivered("fake"), f.send(replacement.capture))
    }

    @Test fun `revoked late transport result is discarded even on same chat reentry`() = runTest {
        val f = Fixture()
        val proposal = f.arm()
        val release = CompletableDeferred<Unit>()
        var transportReturned = false
        f.resolve = {
            f.resolved { _, _ ->
                withContext(NonCancellable) { release.await() }
                transportReturned = true
                "late result"
            }
        }
        var result: Result? = null
        var callerStillActive = false
        val running = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                result = f.send(proposal.capture)
            } catch (_: kotlinx.coroutines.CancellationException) {
                callerStillActive = coroutineContext[kotlinx.coroutines.Job]?.isActive == true
            }
        }
        assertEquals(1, f.transmits)
        f.seam.leave(f.page)
        val reentry = f.seam.activate(f.page.chatId)
        val replacement = f.arm(reentry)
        assertEquals(Result.Rejected, f.send(replacement.capture, page = reentry))
        release.complete(Unit)
        running.join()
        assertTrue(transportReturned)
        assertTrue(callerStillActive)
        assertNull(result)
        assertEquals(1, f.transmits)
        f.resolve = { f.resolved() }
        assertEquals(Result.Delivered("fake"), f.send(replacement.capture, page = reentry))
    }

    @Test fun `exact stop cancels cooperative transport and old stop cannot cancel new capture`() = runTest {
        val f = Fixture()
        val old = f.arm()
        val current = f.arm()
        var cancelled = false
        f.resolve = {
            f.resolved { _, _ ->
                try {
                    CompletableDeferred<Unit>().await()
                    "unexpected"
                } finally {
                    cancelled = true
                }
            }
        }
        val running = launch(start = CoroutineStart.UNDISPATCHED) { f.send(current.capture) }
        assertEquals(1, f.transmits)
        f.seam.stop(f.page, old)
        assertTrue(running.isActive)
        f.seam.stop(f.page, current)
        running.join()
        assertTrue(cancelled)
        assertTrue(running.isCancelled)
        assertEquals(Result.Rejected, f.send(current.capture, ordinal = 1))
        assertEquals(1, f.refreshes)
    }

    @Test fun `revocation disposes a binding returned after the resolver has been cancelled`() = runTest {
        val f = Fixture()
        val proposal = f.arm()
        val bound = f.resolved()
        val release = CompletableDeferred<Unit>()
        f.resolve = {
            withContext(NonCancellable) { release.await() }
            bound
        }
        val running = launch(start = CoroutineStart.UNDISPATCHED) { f.send(proposal.capture) }
        f.seam.stop(f.page, proposal)
        release.complete(Unit)
        running.join()
        assertTrue(running.isCancelled)
        assertFailsWith<IOException> { bound.transport.send(f.pcm) }
        assertEquals(0, f.transmits)
    }

    @Test fun `transport failure consumes the ordinal and does not replay or fall back`() = runTest {
        val f = Fixture()
        val capture = f.arm().capture
        f.resolve = { f.resolved { _, _ -> error("synthetic ambiguous outcome") } }
        assertEquals(Result.Rejected, f.send(capture, ordinal = -1))
        assertEquals(Result.Failed, f.send(capture, ordinal = 4))
        assertEquals(Result.Rejected, f.send(capture, ordinal = 4))
        assertEquals(Result.Rejected, f.send(capture, ordinal = 3))
        assertEquals(1, f.refreshes)
        assertEquals(1, f.transmits)
        f.resolve = { f.resolved() }
        assertEquals(Result.Delivered("fake"), f.send(capture, ordinal = 5))
        assertEquals(2, f.transmits)
    }

    private class Fixture(val request: EffectiveRequest = EffectiveRequest(
        providerId = "synthetic-provider",
        providerLabel = "Synthetic Provider",
        routeKind = RouteKind.MODEL,
        modelOrOperation = "synthetic-model",
        requestUrl = "https://asr.invalid/asr",
        credentialIdentity = CredentialIdentity(),
        routeDiscriminator = "synthetic-format",
    )) {
        val pcm = byteArrayOf(1, 2, 3, 4)
        var refreshes = 0
        var transmits = 0
        var resolve: suspend () -> ResolvedRequest? = { resolved() }
        val seam = CloudDictationRequestHandoff { refreshes++; resolve() }
        val page = seam.activate("synthetic-chat")

        fun resolved(
            effective: EffectiveRequest = request.copy(),
            target: EffectiveRequest = effective,
            transmit: suspend (EffectiveRequest, ByteArray) -> String = { _, _ -> "fake" },
        ) = ResolvedRequest(effective, BoundTransport(target) { snapshot, bytes ->
            transmits++
            transmit(snapshot, bytes)
        })

        fun arm(activation: Activation = page) = assertNotNull(seam.propose(activation, request.copy())).also {
            assertTrue(seam.confirm(activation, it, it.display))
        }

        suspend fun send(capture: CaptureIdentity, ordinal: Long = 0, bytes: ByteArray = pcm, page: Activation = this.page) =
            seam.handoff(page, capture, ordinal, bytes)
    }
}
