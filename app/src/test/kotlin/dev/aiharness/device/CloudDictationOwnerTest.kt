package dev.aiharness.device

import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.settings.SettingsStore.AsrSettings
import dev.aiharness.device.CloudDictationOwner.Attempt
import dev.aiharness.device.CloudDictationRequestHandoff.Result
import dev.aiharness.device.CloudDictationUploadGate.Activation
import dev.aiharness.device.CloudDictationUploadGate.CaptureIdentity
import dev.aiharness.device.CloudDictationUploadGate.Proposal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Timeout
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudDictationOwnerTest {
    @Test fun `only explicit exact displayed consent hands the actual capture to the fake wire`() = runTest {
        val f = Fixture()
        val attempt = f.begin()
        val proposal = f.propose(attempt)
        assertEquals("https://asr.invalid", proposal.display.origin)
        assertEquals("synthetic-asr", proposal.display.modelOrOperation)
        assertNull(f.owner.resolveProposal(attempt))
        assertFalse(f.owner.confirm(attempt, proposal, proposal.display.copy(modelOrOperation = "other")))
        assertEquals(Result.Rejected, f.send(proposal))
        assertEquals(2, f.keyReads)
        assertTrue(f.calls.isEmpty())

        assertTrue(f.owner.confirm(attempt, proposal, proposal.display.copy()))
        assertFalse(f.owner.confirm(attempt, proposal, proposal.display))
        assertEquals(Result.Rejected, f.owner.handoff(f.page, CaptureIdentity(), 40, PCM))
        assertEquals(Result.Rejected, f.send(proposal, -1))
        val sending = async(start = CoroutineStart.UNDISPATCHED) { f.send(proposal, 0) }
        val call = f.calls.single()
        assertEquals("https://asr.invalid/prefix/v1/audio/transcriptions", call.request().url.toString())
        assertEquals("POST", call.request().method)
        assertTrue(call.request().header("Authorization") == "Bearer $TOKEN")
        val body = assertNotNull(call.request().body)
        assertTrue(body.isOneShot())
        val wire = Buffer().also(body::writeTo).readByteArray().toString(Charsets.ISO_8859_1)
        assertTrue("synthetic-asr" in wire && "RIFF" in wire && "WAVE" in wire)
        call.reply()
        assertEquals(Result.Delivered("synthetic text"), sending.await())
        assertEquals(Result.Rejected, f.send(proposal, 0))
        assertEquals(4, f.keyReads)
        assertEquals(1, f.calls.size)
    }

    @Test fun `stop cancel and leave irreversibly revoke the exact displayed attempt`() = runTest {
        for (action in Lifecycle.entries) {
            val f = Fixture()
            val attempt = f.begin()
            val proposal = f.propose(attempt)
            assertTrue(f.owner.confirm(attempt, proposal, proposal.display))
            f.revoke(action, attempt)
            assertFalse(f.owner.confirm(attempt, proposal, proposal.display))
            assertEquals(Result.Rejected, f.send(proposal))
            assertNull(f.owner.resolveProposal(attempt))
            assertNull(f.resolvers.single().resolveFresh()) // Permanently closed, not even a new read.
            assertEquals(2, f.keyReads)
            assertTrue(f.calls.isEmpty())
            if (action == Lifecycle.LEAVE) assertNull(f.owner.begin(f.page))
        }
    }

    @Test fun `same chat reentry and same activation replace even an equal proposal`() = runTest {
        val f = Fixture()
        val first = f.begin()
        val old = f.propose(first)
        val secondPage = f.owner.activate(f.page.chatId)
        assertNotSame(f.page, secondPage)
        val second = f.begin(secondPage)
        val secondProposal = f.propose(second)
        val third = f.begin(secondPage)
        val current = f.propose(third)
        assertEquals(old.display, current.display)
        assertNotSame(old.capture, current.capture)
        assertNotSame(secondProposal.capture, current.capture)
        assertEquals(3, f.resolvers.distinct().size)
        f.owner.leave(f.page)
        f.owner.stop(first)
        f.owner.cancel(second)
        assertNull(f.owner.begin(f.page))
        assertFalse(f.owner.confirm(first, old, old.display))
        assertFalse(f.owner.confirm(third, secondProposal, secondProposal.display))
        assertTrue(f.owner.confirm(third, current, current.display))
        assertEquals(Result.Rejected, f.send(secondProposal, 20, secondPage))
        assertEquals(Result.Rejected, f.send(current, 20, f.page))
        assertNull(f.resolvers[0].resolveFresh())
        assertNull(f.resolvers[1].resolveFresh())
        assertEquals(6, f.keyReads)
        val sending = async(start = CoroutineStart.UNDISPATCHED) { f.send(current, 0, secondPage) }
        f.calls.single().reply()
        assertEquals(Result.Delivered("synthetic text"), sending.await())
    }

    @Test fun `revocation while a proposal read is suspended cannot publish or clear replacement`() = runTest {
        for (action in Lifecycle.entries) {
            val f = Fixture()
            val old = f.begin()
            val unblock = CompletableDeferred<Unit>()
            f.keyReader = {
                if (f.keyReads == 1) withContext(NonCancellable) { unblock.await() }
                f.key
            }
            var seen: Proposal? = null
            val resolving = launch(start = CoroutineStart.UNDISPATCHED) { seen = f.owner.resolveProposal(old) }
            assertEquals(1, f.keyReads)
            f.revoke(action, old)
            assertFalse(resolving.isCompleted)
            assertNull(f.resolvers.single().resolveFresh()) // Must not wait on the suspended read.
            val page = if (action == Lifecycle.LEAVE) f.owner.activate(f.page.chatId) else f.page
            val next = f.begin(page)
            val replacement = f.propose(next)
            unblock.complete(Unit)
            resolving.join()
            assertTrue(resolving.isCancelled)
            assertNull(seen)
            assertEquals(3, f.keyReads) // The old late reader did not continue reading credentials.
            assertTrue(f.owner.confirm(next, replacement, replacement.display))
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun `cancellation after resolution but before proposal publication cannot rearm`() = runTest {
        val f = Fixture()
        val attempt = f.begin()
        val childEntered = CompletableDeferred<Unit>()
        val unblock = CompletableDeferred<Unit>()
        f.keyReader = {
            if (f.keyReads == 2) CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) { childEntered.complete(Unit); unblock.await() }
            }
            f.key
        }
        var seen: Proposal? = null
        val resolving = launch(start = CoroutineStart.UNDISPATCHED) { seen = f.owner.resolveProposal(attempt) }
        assertTrue(childEntered.isCompleted)
        assertEquals(2, f.keyReads)
        // The resolver returned; the proposal scope is still waiting on its injected child.
        resolving.cancel()
        unblock.complete(Unit)
        resolving.join()
        assertNull(seen)
        assertNull(f.resolvers.single().resolveFresh())
        assertNull(f.owner.resolveProposal(attempt))
        assertEquals(2, f.keyReads)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun `revoked fresh read holds the single audio slot until it unwinds across replacement`() = runTest {
        val f = Fixture()
        val old = f.begin()
        val previous = f.propose(old)
        assertTrue(f.owner.confirm(old, previous, previous.display))
        val unblock = CompletableDeferred<Unit>()
        f.keyReader = {
            if (f.keyReads == 3) withContext(NonCancellable) { unblock.await() }
            f.key
        }
        var seen: Result? = null
        val sending = launch(start = CoroutineStart.UNDISPATCHED) { seen = f.send(previous) }
        assertEquals(3, f.keyReads)
        val page = f.owner.activate(f.page.chatId)
        assertNull(f.resolvers.single().resolveFresh())
        val next = f.begin(page)
        val replacement = f.propose(next)
        assertTrue(f.owner.confirm(next, replacement, replacement.display))
        assertEquals(Result.Rejected, f.send(replacement, 0, page))
        assertEquals(5, f.keyReads)
        assertTrue(f.calls.isEmpty())
        unblock.complete(Unit)
        sending.join()
        assertTrue(sending.isCancelled)
        assertNull(seen)
        assertEquals(5, f.keyReads)
        val fresh = async(start = CoroutineStart.UNDISPATCHED) { f.send(replacement, 0, page) }
        f.calls.single().reply()
        assertEquals(Result.Delivered("synthetic text"), fresh.await())
    }

    @Test fun `active transport cancellation suppresses late text and cannot cancel replacement`() = runTest {
        val f = Fixture()
        val old = f.begin()
        val previous = f.propose(old)
        assertTrue(f.owner.confirm(old, previous, previous.display))
        var seen: Result? = null
        val sending = launch(start = CoroutineStart.UNDISPATCHED) { seen = f.send(previous) }
        val cancelled = f.calls.single()
        f.owner.cancel(old)
        assertTrue(cancelled.isCanceled())
        assertNull(f.resolvers.single().resolveFresh())
        val next = f.begin()
        val replacement = f.propose(next)
        assertTrue(f.owner.confirm(next, replacement, replacement.display))
        cancelled.reply()
        sending.join()
        assertTrue(sending.isCancelled)
        assertNull(seen)
        val current = async(start = CoroutineStart.UNDISPATCHED) { f.send(replacement) }
        f.owner.stop(old)
        val live = f.calls.last()
        assertNotSame(cancelled, live)
        assertFalse(live.isCanceled())
        live.reply()
        assertEquals(Result.Delivered("synthetic text"), current.await())
        assertEquals(2, f.calls.size)
    }

    @Test fun `same display endpoint change rotation and unknown target close attempt without fallback`() = runTest {
        val mutations: List<(Fixture) -> Unit> = listOf(
            { it.providers = listOf(it.provider.copy(baseUrl = "https://asr.invalid/other/v1")) },
            { it.key = "synthetic-rotated-token" },
            { it.providers = emptyList() },
        )
        for (change in mutations) {
            val f = Fixture()
            val old = f.begin()
            val proposal = f.propose(old)
            assertTrue(f.owner.confirm(old, proposal, proposal.display))
            change(f)
            assertEquals(Result.Rejected, f.send(proposal))
            val reads = f.keyReads
            f.providers = listOf(f.provider)
            f.key = TOKEN
            assertNull(f.resolvers.single().resolveProposal())
            assertFalse(f.owner.confirm(old, proposal, proposal.display))
            assertEquals(Result.Rejected, f.send(proposal, 1))
            assertEquals(reads, f.keyReads)
            val next = f.begin()
            val sameDisplay = f.propose(next)
            assertEquals(proposal.display, sameDisplay.display)
            assertEquals(Result.Rejected, f.send(sameDisplay))
            assertTrue(f.calls.isEmpty())
        }
    }

    private enum class Lifecycle { STOP, CANCEL, LEAVE }

    private class Fixture {
        val provider = ProviderEntity(
            "synthetic-provider", "Synthetic Provider", ProviderRepository.API_OPENAI,
            "https://asr.invalid/prefix/v1", "synthetic-reference", createdAt = 1,
        )
        var providers = listOf(provider)
        var key: String? = TOKEN
        var keyReads = 0
        var keyReader: suspend () -> String? = { key }
        val calls = mutableListOf<FakeCall>()
        val resolvers = mutableListOf<CloudDictationRequestResolver>()
        val owner = CloudDictationOwner {
            CloudDictationRequestResolver(
                readSettings = { AsrSettings(provider.id, "synthetic-asr") },
                readProviders = { providers },
                readCredential = { keyReads++; keyReader() },
                transport = CloudDictationTransportAdapter.forTesting { FakeCall(it).also(calls::add) },
            ).also(resolvers::add)
        }
        val page = owner.activate("synthetic-chat")
        fun begin(activation: Activation = page) = assertNotNull(owner.begin(activation))
        suspend fun propose(attempt: Attempt) = assertNotNull(owner.resolveProposal(attempt))
        suspend fun send(proposal: Proposal, ordinal: Long = 0, activation: Activation = page) =
            owner.handoff(activation, proposal.capture, ordinal, PCM)

        fun revoke(action: Lifecycle, attempt: Attempt) = when (action) {
            Lifecycle.STOP -> owner.stop(attempt)
            Lifecycle.CANCEL -> owner.cancel(attempt)
            Lifecycle.LEAVE -> owner.leave(page)
        }
    }

    private class FakeCall(private val prepared: Request) : Call {
        private lateinit var callback: Callback
        private var cancelled = false
        override fun request() = prepared
        override fun enqueue(responseCallback: Callback) { callback = responseCallback }
        override fun execute(): Response = error("Only fake asynchronous calls")
        override fun cancel() { cancelled = true }
        override fun isExecuted() = ::callback.isInitialized
        override fun isCanceled() = cancelled
        override fun timeout() = Timeout.NONE
        override fun clone(): Call = error("No replay")
        fun reply() = callback.onResponse(this, Response.Builder().request(prepared).protocol(Protocol.HTTP_1_1)
            .code(200).message("OK").body("""{"text":"synthetic text"}""".toResponseBody()).build())
    }

    private companion object {
        const val TOKEN = "synthetic-lifecycle-token"
        val PCM = byteArrayOf(1, 2, 3, 4)
    }
}
