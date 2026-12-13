package dev.aiharness.device

import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.settings.SettingsStore.AsrSettings
import dev.aiharness.device.CloudDictationRequestHandoff.Result
import dev.aiharness.device.CloudDictationRequestResolver.HostKind
import dev.aiharness.device.CloudDictationUploadGate.RouteKind
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Timeout
import org.junit.Test

class CloudDictationRequestResolverTest {
    @Test fun `unchanged proposal and fresh handoff bind exactly one synthetic WAV upload`() = runTest {
        val f = Fixture()
        val effective = assertNotNull(f.resolver.resolveProposal())
        val same = assertNotNull(f.resolver.resolveFresh())
        assertEquals(effective, same.effective)
        assertSame(effective.credentialIdentity, same.effective.credentialIdentity)
        assertSame(same.effective, same.transport.target)
        val seam = f.handoff()
        val page = seam.activate("synthetic-chat")
        val proposal = assertNotNull(seam.propose(page, effective))
        assertEquals("Synthetic Provider", proposal.display.provider)
        assertEquals("https://asr.invalid", proposal.display.origin)
        assertEquals(RouteKind.MODEL, proposal.display.routeKind)
        assertEquals("fixture-asr", proposal.display.modelOrOperation)
        assertEquals(Result.Rejected, seam.handoff(page, proposal.capture, 0, PCM))
        assertTrue(f.calls.uploads.isEmpty())
        assertTrue(seam.confirm(page, proposal, proposal.display))
        assertEquals(Result.Delivered("synthetic text"), seam.handoff(page, proposal.capture, 0, PCM))
        assertEquals(Result.Rejected, seam.handoff(page, proposal.capture, 0, PCM))
        val sent = f.calls.uploads.single()
        assertEquals("https://asr.invalid/gateway/v1/audio/transcriptions", effective.requestUrl)
        assertEquals(effective.requestUrl, sent.url)
        assertEquals("POST", sent.method)
        assertTrue(sent.onlyExpectedAuthorization)
        assertTrue(sent.oneShot)
        checkWav(sent, expectedModel = "fixture-asr")
    }

    @Test fun `fixed operation follows the configured DeepSeek route and sends no model`() = runTest {
        val f = Fixture(row = provider(base = "https://deepseek.fixture.invalid/gateway/v1/"))
        val proposal = assertNotNull(f.resolver.resolveProposal())
        f.settings = f.settings.copy(asrModel = "not used by the fixed operation")
        val resolved = assertNotNull(f.resolver.resolveFresh())
        assertEquals(proposal, resolved.effective)
        assertEquals(RouteKind.FIXED_OPERATION, resolved.effective.routeKind)
        assertEquals("deepseek-asr", resolved.effective.modelOrOperation)
        assertEquals("synthetic text", resolved.transport.send(PCM))
        val sent = f.calls.uploads.single()
        assertEquals("https://deepseek.fixture.invalid/gateway/v1/tools/asr", sent.url)
        assertTrue(sent.onlyExpectedAuthorization)
        checkWav(sent, expectedModel = null)
    }

    @Test fun `rotation with same display and observed rollback never reuse consent revision`() = runTest {
        val f = Fixture()
        val seam = f.handoff()
        val page = seam.activate("synthetic-chat")
        val before = assertNotNull(f.resolver.resolveProposal())
        val proposal = assertNotNull(seam.propose(page, before))
        assertTrue(seam.confirm(page, proposal, proposal.display))
        f.key = SECOND_TOKEN // Same reference and provider row, different vault value.
        val rotated = assertNotNull(f.resolver.resolveProposal())
        assertEquals(before, rotated.copy(credentialIdentity = before.credentialIdentity))
        assertNotSame(before.credentialIdentity, rotated.credentialIdentity)
        f.key = FIRST_TOKEN
        val rollback = assertNotNull(f.resolver.resolveProposal())
        assertNotSame(before.credentialIdentity, rollback.credentialIdentity)
        assertNotSame(rotated.credentialIdentity, rollback.credentialIdentity)
        assertEquals(Result.Rejected, seam.handoff(page, proposal.capture, 0, PCM))
        assertTrue(f.calls.uploads.isEmpty())
        val next = assertNotNull(seam.propose(page, rollback))
        assertEquals(proposal.display, next.display)
    }

    @Test fun `disappearance and observed config rollback break continuity with zero calls`() = runTest {
        val f = Fixture()
        val seam = f.handoff()
        val page = seam.activate("synthetic-chat")
        val before = assertNotNull(f.resolver.resolveProposal())
        val proposal = assertNotNull(seam.propose(page, before))
        assertTrue(seam.confirm(page, proposal, proposal.display))
        f.key = null
        assertNull(f.resolver.resolveProposal())
        f.key = FIRST_TOKEN
        val restored = assertNotNull(f.resolver.resolveProposal())
        assertNotSame(before.credentialIdentity, restored.credentialIdentity)
        val original = f.rows.single()
        f.rows = emptyList()
        assertNull(f.resolver.resolveFresh())
        f.rows = listOf(original.copy(baseUrl = "https://asr.invalid/replacement/v1"))
        val changed = assertNotNull(f.resolver.resolveProposal())
        f.rows = listOf(original)
        val rollback = assertNotNull(f.resolver.resolveProposal())
        assertNotSame(restored.credentialIdentity, rollback.credentialIdentity)
        assertNotSame(changed.credentialIdentity, rollback.credentialIdentity)
        assertEquals(Result.Rejected, seam.handoff(page, proposal.capture, 0, PCM))
        assertTrue(f.calls.uploads.isEmpty())
    }

    @Test fun `provider model URL and key reference changes all reject existing handoff`() = runTest {
        val changes = listOf<(Fixture) -> Unit>(
            { it.rows = listOf(it.rows.single().copy(id = "other-provider")); it.settings = it.settings.copy(audioProviderId = "other-provider") },
            { it.settings = it.settings.copy(asrModel = "replacement-model") },
            { it.rows = listOf(it.rows.single().copy(baseUrl = "https://asr.invalid/replacement/v1")) },
            { it.rows = listOf(it.rows.single().copy(keyRef = "different-fixture-ref")) },
            { it.key = SECOND_TOKEN },
        )
        for (change in changes) {
            val f = Fixture()
            val seam = f.handoff()
            val page = seam.activate("synthetic-chat")
            val before = assertNotNull(f.resolver.resolveProposal())
            val proposal = assertNotNull(seam.propose(page, before))
            assertTrue(seam.confirm(page, proposal, proposal.display))
            change(f)
            assertEquals(Result.Rejected, seam.handoff(page, proposal.capture, 0, PCM))
            assertNotSame(before.credentialIdentity, assertNotNull(f.resolver.resolveProposal()).credentialIdentity)
            assertTrue(f.calls.uploads.isEmpty())
        }
    }

    @Test fun `explicit selection never falls back and blank policy requires one official candidate`() = runTest {
        val official = provider(id = "official", base = "https://openai.fixture.invalid")
        val f = Fixture()
        val explicit = f.rows.single()
        f.rows = listOf(official)
        assertNull(f.resolver.resolveFresh()) // An explicit id is missing.
        f.rows += explicit.copy(apiType = ProviderRepository.API_ANTHROPIC)
        assertNull(f.resolver.resolveFresh()) // An explicit id has an unsupported wire type.
        assertEquals(0, f.keyReads)
        f.rows = listOf(official, explicit)
        f.keyReader = { if (it.id == explicit.id) null else FIRST_TOKEN }
        assertNull(f.resolver.resolveFresh())
        assertEquals(1, f.keyReads) // No probe of the official alternative.
        f.settings = f.settings.copy(audioProviderId = "")
        val unique = assertNotNull(f.resolver.resolveProposal())
        assertEquals(official.id, unique.providerId)
        assertEquals("https://openai.fixture.invalid/v1/audio/transcriptions", unique.requestUrl)
        f.rows += provider(id = "second-official", base = "https://deepseek.fixture.invalid/v1")
        assertNull(f.resolver.resolveFresh())
        assertEquals(3, f.keyReads) // Ambiguity rejected without testing either credential.
        f.rows = listOf(explicit)
        assertNull(f.resolver.resolveFresh()) // No autonomous selection of a custom host.
        assertTrue(f.calls.uploads.isEmpty())
    }

    @Test fun `unsupported and normalized targets are unavailable even for explicit selection`() = runTest {
        val invalid = listOf(
            "http://asr.invalid/v1", "https://user@asr.invalid/v1", "https://@asr.invalid/v1",
            "https://asr.invalid/v1?", "https://asr.invalid/v1#", "https://ASR.invalid/v1",
            "https://asr.invalid:443/v1", "https://asr.invalid:0444/v1", "https://asr.invalid:0/v1",
            "https://asr.invalid/v2", "https://asr.invalid/prefix", "https://asr.invalid/v1/audio/transcriptions",
            "https://asr.invalid/prefix/../v1", "https://asr.invalid/%2e/v1", "https://asr.invalid//v1",
            "https://asr.invalid/v1//", "https://deepseek.fixture.invalid/v1/v1",
        )
        for (base in invalid) {
            val f = Fixture(row = provider(base = base))
            assertNull(f.resolver.resolveProposal())
            assertNull(f.resolver.resolveFresh())
            assertTrue(f.calls.uploads.isEmpty())
        }
    }

    @Test fun `changes sampled inside either credential read fail closed without retry`() = runTest {
        val changes = listOf<(Fixture) -> Unit>(
            { it.settings = it.settings.copy(asrModel = "changed-during-read") },
            { it.rows = listOf(it.rows.single().copy(baseUrl = "https://asr.invalid/different/v1")) },
            { it.key = SECOND_TOKEN },
        )
        for (change in changes) {
            val f = Fixture()
            val before = assertNotNull(f.resolver.resolveProposal())
            val originalRows = f.rows
            val originalSettings = f.settings
            f.keyReads = 0
            f.keyReader = {
                val observed = f.key
                if (f.keyReads == 1) change(f)
                observed
            }
            assertNull(f.resolver.resolveFresh())
            assertTrue(f.keyReads in 1..2)
            f.rows = originalRows
            f.settings = originalSettings
            f.key = FIRST_TOKEN
            val restored = assertNotNull(f.resolver.resolveProposal())
            assertNotSame(before.credentialIdentity, restored.credentialIdentity)
            f.keyReads = 0
            f.keyReader = {
                if (f.keyReads == 2) f.settings = f.settings.copy(audioProviderId = "no-such-provider")
                f.key
            }
            assertNull(f.resolver.resolveFresh())
            assertEquals(2, f.keyReads)
            assertTrue(f.calls.uploads.isEmpty())
        }
    }

    @Test fun `late suspended observation is serialized and cannot publish stale credential`() = runTest {
        val f = Fixture()
        val before = assertNotNull(f.resolver.resolveProposal())
        val unblock = CompletableDeferred<Unit>()
        f.keyReads = 0
        f.keyReader = {
            val value = f.key
            if (f.keyReads == 1) unblock.await()
            value
        }
        val earlier = async(start = CoroutineStart.UNDISPATCHED) { f.resolver.resolveFresh() }
        assertEquals(1, f.keyReads)
        f.key = SECOND_TOKEN
        val later = async(start = CoroutineStart.UNDISPATCHED) { f.resolver.resolveFresh() }
        assertFalse(later.isCompleted)
        assertEquals(1, f.keyReads)
        unblock.complete(Unit)
        assertNull(earlier.await())
        val settled = assertNotNull(later.await())
        assertNotSame(before.credentialIdentity, settled.effective.credentialIdentity)
        assertSame(settled.effective.credentialIdentity, assertNotNull(f.resolver.resolveProposal()).credentialIdentity)
        assertTrue(f.calls.uploads.isEmpty())
    }

    @Test fun `cancelled active resolver cannot publish even if fake read returns a value`() = runTest {
        val f = Fixture()
        val before = assertNotNull(f.resolver.resolveProposal())
        val seam = f.handoff()
        val page = seam.activate("synthetic-chat")
        val proposal = assertNotNull(seam.propose(page, before))
        assertTrue(seam.confirm(page, proposal, proposal.display))
        f.keyReads = 0
        f.keyReader = {
            if (f.keyReads == 2) currentCoroutineContext().cancel()
            f.key
        }
        val running = async(start = CoroutineStart.UNDISPATCHED) { seam.handoff(page, proposal.capture, 0, PCM) }
        assertTrue(running.isCancelled)
        assertTrue(f.calls.uploads.isEmpty())
        f.keyReader = { f.key }
        val after = assertNotNull(f.resolver.resolveProposal())
        assertNotSame(before.credentialIdentity, after.credentialIdentity)
    }

    @Test fun `close discards the outstanding wire binding and permanently prevents rereads`() = runTest {
        val f = Fixture()
        val issued = assertNotNull(f.resolver.resolveFresh())
        f.resolver.close()
        f.resolver.close()
        assertFailsWith<IOException> { issued.transport.send(PCM) }
        assertNull(f.resolver.resolveProposal())
        assertNull(f.resolver.resolveFresh())
        assertEquals(2, f.keyReads)
        assertTrue(f.calls.uploads.isEmpty())
    }

    @Test fun `close fences a suspended proposal even without coroutine cancellation`() = runTest {
        val f = Fixture()
        val unblock = CompletableDeferred<Unit>()
        f.settingsReader = { unblock.await(); f.settings }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { f.resolver.resolveProposal() }
        assertFalse(waiting.isCompleted)
        f.resolver.close()
        assertNull(f.resolver.resolveFresh())
        unblock.complete(Unit)
        assertNull(waiting.await())
        assertFalse(waiting.isCancelled)
        assertEquals(0, f.keyReads)
        assertTrue(f.calls.uploads.isEmpty())
    }

    @Test fun `invalid secret label and raw storage failures never reach consent or transport`() = runTest {
        val f = Fixture()
        val first = assertNotNull(f.resolver.resolveProposal())
        assertEquals("EffectiveRequest(redacted)", first.toString())
        f.keyReader = { throw IOException(FIRST_TOKEN) }
        assertNull(f.resolver.resolveFresh())
        f.keyReader = { throw CancellationException(FIRST_TOKEN) }
        val cancelled = runCatching { f.resolver.resolveProposal() }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        assertEquals("Cloud dictation observation cancelled", cancelled.message)
        assertNull(cancelled.cause)
        f.keyReader = { f.key }
        f.key = "invalid\r\ncredential"
        assertNull(f.resolver.resolveProposal())
        f.key = FIRST_TOKEN
        f.rows = f.rows.map { it.copy(name = "Synthetic $FIRST_TOKEN") }
        assertNull(f.resolver.resolveProposal())
        f.rows = listOf(provider())
        f.key = FIRST_TOKEN
        f.settings = f.settings.copy(asrModel = FIRST_TOKEN)
        assertNull(f.resolver.resolveProposal())
        f.settings = f.settings.copy(asrModel = "unsupported model")
        assertNull(f.resolver.resolveFresh())
        f.settings = f.settings.copy(asrModel = "fixture-asr")
        f.settingsReader = { throw IOException(FIRST_TOKEN) }
        assertNull(f.resolver.resolveFresh())
        f.settingsReader = { f.settings }
        assertNotSame(first.credentialIdentity, assertNotNull(f.resolver.resolveProposal()).credentialIdentity)
        assertTrue(f.calls.uploads.isEmpty())
    }

    private class Fixture(row: ProviderEntity = provider()) {
        var settings = AsrSettings(row.id, "fixture-asr")
        var settingsReader: suspend () -> AsrSettings = { settings }
        var rows = listOf(row)
        var key: String? = FIRST_TOKEN
        var keyReads = 0
        var keyReader: suspend (ProviderEntity) -> String? = { key }
        val calls = SyntheticCalls { key }
        val resolver = CloudDictationRequestResolver(
            readSettings = { settingsReader() },
            readProviders = { rows },
            readCredential = { keyReads++; keyReader(it) },
            transport = CloudDictationTransportAdapter.forTesting(calls),
            classifyHost = {
                when (runCatching { URI(it).host }.getOrNull()) {
                    "openai.fixture.invalid" -> HostKind.OFFICIAL_OPENAI
                    "deepseek.fixture.invalid" -> HostKind.OFFICIAL_DEEPSEEK
                    else -> HostKind.OTHER
                }
            },
        )
        fun handoff() = CloudDictationRequestHandoff(resolver::resolveFresh)
    }

    private class SyntheticCalls(private val expectedToken: () -> String?) : Call.Factory {
        val uploads = mutableListOf<Upload>()
        override fun newCall(request: Request): Call = object : Call {
            override fun request() = request
            override fun enqueue(responseCallback: Callback) {
                val body = checkNotNull(request.body)
                val buffer = Buffer().also(body::writeTo)
                uploads += Upload(
                    request.url.toString(), request.method,
                    request.headers.names() == setOf("Authorization") &&
                        request.header("Authorization") == "Bearer ${expectedToken()}",
                    body.isOneShot(), body.contentType().toString(), buffer.readByteArray(),
                )
                responseCallback.onResponse(this, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body("""{"text":"synthetic text"}""".toResponseBody()).build())
            }
            override fun execute(): Response = error("Unexpected synchronous call")
            override fun cancel() = Unit
            override fun isExecuted() = false
            override fun isCanceled() = false
            override fun timeout() = Timeout.NONE
            override fun clone() = error("Unexpected call clone")
        }
    }

    private class Upload(
        val url: String, val method: String, val onlyExpectedAuthorization: Boolean,
        val oneShot: Boolean, val contentType: String, val body: ByteArray,
    )

    private fun checkWav(upload: Upload, expectedModel: String?) {
        assertTrue(upload.contentType.startsWith("multipart/form-data; boundary="))
        val wire = upload.body.toString(Charsets.ISO_8859_1)
        val marker = "--${upload.contentType.substringAfter("boundary=")}"
        val modelPart = if (expectedModel == null) "" else
            "$marker\r\nContent-Disposition: form-data; name=\"model\"\r\n" +
                "Content-Length: ${expectedModel.length}\r\n\r\n$expectedModel\r\n"
        val envelope = modelPart + "$marker\r\nContent-Disposition: form-data; name=\"file\"; filename=\"utterance.wav\"\r\n" +
            "Content-Type: audio/wav\r\nContent-Length: ${44 + PCM.size}\r\n\r\n"
        assertTrue(wire.startsWith(envelope))
        val start = envelope.length
        val wav = ByteBuffer.wrap(upload.body.copyOfRange(start, start + 44 + PCM.size)).order(ByteOrder.LITTLE_ENDIAN)
        fun take(size: Int) = ByteArray(size).also { wav.get(it) }
        fun tag(size: Int) = take(size).toString(Charsets.US_ASCII)
        assertEquals("RIFF", tag(4))
        assertEquals(36 + PCM.size, wav.int)
        assertEquals("WAVEfmt ", tag(8))
        assertEquals(16, wav.int)
        assertEquals(1, wav.short.toInt())
        assertEquals(1, wav.short.toInt())
        assertEquals(16_000, wav.int)
        assertEquals(32_000, wav.int)
        assertEquals(2, wav.short.toInt())
        assertEquals(16, wav.short.toInt())
        assertEquals("data", tag(4))
        assertEquals(PCM.size, wav.int)
        assertContentEquals(PCM, take(PCM.size))
        assertEquals("\r\n--${upload.contentType.substringAfter("boundary=")}--\r\n", wire.substring(start + 44 + PCM.size))
    }

    companion object {
        private const val FIRST_TOKEN = "synthetic-only-bearer-a"
        private const val SECOND_TOKEN = "synthetic-only-bearer-b"
        private val PCM = byteArrayOf(1, -2, 3, -4)
        private fun provider(id: String = "fixture-provider", base: String = "https://asr.invalid/gateway/v1") =
            ProviderEntity(id, "Synthetic Provider", ProviderRepository.API_OPENAI, base, "fixture-ref", createdAt = 1)
    }
}
