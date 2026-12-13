package dev.aiharness.device

import dev.aiharness.device.CloudDictationRecipientBinding.CredentialIdentity
import dev.aiharness.device.CloudDictationRecipientBinding.EffectiveRequest
import dev.aiharness.device.CloudDictationRequestHandoff.ResolvedRequest
import dev.aiharness.device.CloudDictationRequestHandoff.Result
import dev.aiharness.device.CloudDictationTransportAdapter.BoundBearer
import dev.aiharness.device.CloudDictationTransportAdapter.Companion.DEEPSEEK_ASR
import dev.aiharness.device.CloudDictationTransportAdapter.Companion.DEEPSEEK_MULTIPART
import dev.aiharness.device.CloudDictationTransportAdapter.Companion.OPENAI_MULTIPART
import dev.aiharness.device.CloudDictationUploadGate.RouteKind
import java.io.IOException
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CloudDictationTransportAdapterTest {
    @Test fun `only the exact confirmed URL and synthetic multipart go through the SP19C seam`() = runTest {
        val f = Fixture()
        val fresh = f.target.copy()
        val bound = f.bound(fresh)
        assertSame(fresh, bound.target)
        val seam = CloudDictationRequestHandoff { ResolvedRequest(fresh, bound) }
        val page = seam.activate("synthetic-chat")
        val proposal = assertNotNull(seam.propose(page, f.target))
        assertEquals(Result.Rejected, seam.handoff(page, proposal.capture, 0, f.pcm))
        assertTrue(f.calls.isEmpty())
        assertTrue(seam.confirm(page, proposal, proposal.display))
        val sent = async(start = CoroutineStart.UNDISPATCHED) { seam.handoff(page, proposal.capture, 0, f.pcm) }
        val call = f.calls.single()
        val request = call.request()
        assertEquals(fresh.requestUrl, request.url.toString())
        assertEquals("POST", request.method)
        assertEquals(setOf("Authorization"), request.headers.names())
        assertEquals("Bearer $DUMMY_TOKEN", request.header("Authorization"))
        checkMultipart(request, f.pcm, fresh.modelOrOperation)
        val response = call.reply(200, """{"text":" synthetic {\"words\"} ","extra":[1,{}]}""")
        assertEquals(Result.Delivered(" synthetic {\"words\"} "), sent.await())
        assertTrue(response.closed)
        assertEquals(Result.Rejected, seam.handoff(page, proposal.capture, 0, f.pcm))
        assertSanitized(assertFailsWith<IOException> { bound.send(f.pcm) })
        assertEquals(1, f.calls.size)
    }

    @Test fun `DeepSeek fixed operation sends only a WAV file and keeps its exact path`() = runTest {
        val f = Fixture()
        val target = f.target.copy(
            routeKind = RouteKind.FIXED_OPERATION,
            modelOrOperation = DEEPSEEK_ASR,
            routeDiscriminator = DEEPSEEK_MULTIPART,
            requestUrl = "https://deepseek-asr.invalid/prefix/v1/tools/asr",
        )
        val running = async(start = CoroutineStart.UNDISPATCHED) { f.bound(target).send(f.pcm) }
        val call = f.calls.single()
        assertEquals(target.requestUrl, call.request().url.toString())
        assertEquals("Bearer $DUMMY_TOKEN", call.request().header("Authorization"))
        checkMultipart(call.request(), f.pcm, null)
        assertTrue(call.reply(200, """{"text":"synthetic"}""").closed)
        assertEquals("synthetic", running.await())
    }

    @Test fun `wrong credentials target or revision and changed SP19C target cause zero calls`() = runTest {
        val f = Fixture()
        val target = f.target
        val changed = target.copy(requestUrl = "https://asr.invalid/replacement/v1/audio/transcriptions")
        for (wrong in listOf(changed, target.copy(credentialIdentity = CredentialIdentity()),
            target.copy(providerId = "wrong-provider"), target.copy(modelOrOperation = "different-model"))) {
            assertNull(f.adapter.bind(target, BoundBearer(wrong, DUMMY_TOKEN)))
        }
        for (token in listOf("", "dummy\r\nX-Injected: unsafe", " dummy", "é", "a".repeat(4097))) {
            assertNull(f.adapter.bind(target, BoundBearer(target, token)))
        }
        assertEquals("BoundBearer(redacted)", BoundBearer(target, DUMMY_TOKEN).toString())

        var resolved = ResolvedRequest(target, f.bound(changed))
        val seam = CloudDictationRequestHandoff { resolved }
        val page = seam.activate("synthetic-chat")
        for (fresh in listOf(changed, target.copy(credentialIdentity = CredentialIdentity()))) {
            val proposal = assertNotNull(seam.propose(page, target))
            assertTrue(seam.confirm(page, proposal, proposal.display))
            assertEquals(Result.Rejected, seam.handoff(page, proposal.capture, 0, f.pcm))
            resolved = ResolvedRequest(fresh, f.bound(fresh))
        }
        val proposal = assertNotNull(seam.propose(page, target))
        assertTrue(seam.confirm(page, proposal, proposal.display))
        assertEquals(Result.Rejected, seam.handoff(page, proposal.capture, 0, f.pcm))
        assertTrue(f.calls.isEmpty())
    }

    @Test fun `explicit discard and rejected admission both terminally dispose the binding`() = runTest {
        val f = Fixture()
        val unused = f.bound()
        unused.discard()
        unused.discard()
        assertSanitized(assertFailsWith<IOException> { unused.send(f.pcm) })

        val mismatched = f.bound(f.target.copy(credentialIdentity = CredentialIdentity()))
        val handoff = CloudDictationRequestHandoff { ResolvedRequest(f.target, mismatched) }
        val page = handoff.activate("synthetic-chat")
        val proposal = assertNotNull(handoff.propose(page, f.target))
        assertTrue(handoff.confirm(page, proposal, proposal.display))
        assertEquals(Result.Rejected, handoff.handoff(page, proposal.capture, 0, f.pcm))
        assertSanitized(assertFailsWith<IOException> { mismatched.send(f.pcm) })
        assertTrue(f.calls.isEmpty())
    }

    @Test fun `invalid URL and inconsistent or unknown wire format never create a call`() {
        val f = Fixture()
        val path = "/v1/audio/transcriptions"
        val invalidUrls = listOf(
            "http://asr.invalid$path", "HTTPS://asr.invalid$path", "https://ASR.invalid$path",
            "https://asr.invalid:443$path", "https://asr.invalid:0$path", "https://asr.invalid:65536$path",
            "https://dummy@asr.invalid$path", "https://@asr.invalid$path", "${f.target.requestUrl}?",
            "${f.target.requestUrl}?key=dummy", "${f.target.requestUrl}#", "${f.target.requestUrl}#dummy",
            "https://asr.invalid/base/../v1/audio/transcriptions", "https://asr.invalid/%2e$path",
            "https://asr.invalid/a%2fb$path", "https://asr.invalid//$path", " ${f.target.requestUrl}",
            "https://asr.invalid\\v1/audio/transcriptions", "https:opaque.invalid$path", "https://asr.invalid",
        )
        val invalid = invalidUrls.map { f.target.copy(requestUrl = it) } + listOf(
            f.target.copy(routeKind = RouteKind.FIXED_OPERATION),
            f.target.copy(routeDiscriminator = "unsupported"),
            f.target.copy(routeDiscriminator = DEEPSEEK_MULTIPART),
            f.target.copy(modelOrOperation = "model//mistake"),
            f.target.copy(modelOrOperation = "a".repeat(257)),
            f.target.copy(requestUrl = "https://asr.invalid/v1/audio/speech"),
            f.target.copy(routeKind = RouteKind.FIXED_OPERATION, modelOrOperation = DEEPSEEK_ASR,
                routeDiscriminator = DEEPSEEK_MULTIPART),
            f.target.copy(routeKind = RouteKind.FIXED_OPERATION, modelOrOperation = "unknown-operation",
                routeDiscriminator = DEEPSEEK_MULTIPART, requestUrl = "https://asr.invalid/v1/tools/asr"),
        )
        invalid.forEach { assertNull(f.adapter.bind(it, BoundBearer(it, DUMMY_TOKEN))) }
        assertTrue(f.calls.isEmpty())
    }

    @Test fun `bounded PCM requires whole pairs and maximum WAV has only the original data`() = runTest {
        val f = Fixture()
        for (size in listOf(0, 1, 3, 320_001, 320_002)) {
            assertSanitized(assertFailsWith<IOException> { f.bound().send(ByteArray(size)) })
        }
        assertTrue(f.calls.isEmpty())
        val pcm = ByteArray(320_000) { it.toByte() }
        val running = async(start = CoroutineStart.UNDISPATCHED) { f.bound().send(pcm) }
        val call = f.calls.single()
        checkMultipart(call.request(), pcm, f.target.modelOrOperation)
        assertTrue(call.reply(200, """{"text":"bounded"}""").closed)
        assertEquals("bounded", running.await())
    }

    @Test fun `revocation cancels the call discards pending audio and closes a late reply without reading`() = runTest {
        val f = Fixture()
        val seam = CloudDictationRequestHandoff { ResolvedRequest(f.target, f.bound()) }
        val page = seam.activate("synthetic-chat")
        val proposal = assertNotNull(seam.propose(page, f.target))
        assertTrue(seam.confirm(page, proposal, proposal.display))
        var outcome: Result? = null
        val running = launch(start = CoroutineStart.UNDISPATCHED) { outcome = seam.handoff(page, proposal.capture, 0, f.pcm) }
        val call = f.calls.single()
        seam.leave(page)
        running.join()
        assertTrue(running.isCancelled)
        assertTrue(call.isCanceled())
        assertContentEquals(byteArrayOf(1, 2, 3, 4), f.pcm)
        assertSanitized(assertFailsWith<IOException> { call.request().body!!.writeTo(Buffer()) })
        val late = call.reply(200, """{"text":"ignore late synthetic result"}""")
        assertTrue(late.closed)
        assertEquals(0, late.bytesRead)
        assertNull(outcome)
        assertEquals(1, f.calls.size)
    }

    @Test fun `cancellation after callback before dispatch does not deliver text`() = runTest {
        val f = Fixture()
        var seen: String? = null
        val running = launch(start = CoroutineStart.UNDISPATCHED) { seen = f.bound().send(f.pcm) }
        val call = f.calls.single()
        assertTrue(call.reply(200, """{"text":"already closed"}""").closed)
        running.cancel()
        running.join()
        assertNull(seen)
        assertTrue(call.isCanceled())
    }

    @Test fun `success JSON byte text and nesting limits fail closed without provider data`() = runTest {
        val f = Fixture()
        val oversized = """{"text":"$DUMMY_TOKEN"}""".padEnd(65_537, ' ')
        val invalid = listOf(
            Body("".toByteArray()), Body("[1,2]".toByteArray()), Body("{}".toByteArray()),
            Body("""{"text":42}""".toByteArray()), Body("""{"text":null}""".toByteArray()),
            Body("""{"text":{"unexpected":true}}""".toByteArray()), Body("""{"text":" "}""".toByteArray()),
            Body("""{"text":"$DUMMY_TOKEN""".toByteArray()), Body(oversized.toByteArray()),
            Body(oversized.toByteArray(), length = 1),
            Body("""{"text":"${"x".repeat(8193)}"}""".toByteArray()),
            Body("""{"text":"ok","deep":${"[".repeat(32)}0${"]".repeat(32)}}""".toByteArray()),
            Body("""{"text":"ok"}""".toByteArray(), length = 65_537),
            Body("""{"text":"""".toByteArray() + byteArrayOf(0xc3.toByte(), 0x28) + "\"}".toByteArray()),
        )
        for (body in invalid) {
            val running = async(start = CoroutineStart.UNDISPATCHED) { assertFailsWith<IOException> { f.bound().send(f.pcm) } }
            f.calls.last().reply(200, body)
            assertSanitized(running.await())
            assertTrue(body.closed)
            assertTrue(body.bytesRead <= 65_537)
        }
        assertEquals(0, invalid[12].bytesRead)
        val validText = "x".repeat(8192)
        val running = async(start = CoroutineStart.UNDISPATCHED) { f.bound().send(f.pcm) }
        val valid = """{"text":"$validText"}""".padEnd(65_536, ' ')
        assertTrue(f.calls.last().reply(200, valid).closed)
        assertEquals(validText, running.await())
        assertEquals(invalid.size + 1, f.calls.size)
    }

    @Test fun `HTTP redirects auth challenges and retryable 5xx are terminal without reading their body`() = runTest {
        val f = Fixture()
        for (code in listOf(301, 302, 303, 307, 308, 401, 407, 408, 421, 500, 503)) {
            val count = f.calls.size
            val bound = f.bound()
            val running = async(start = CoroutineStart.UNDISPATCHED) { assertFailsWith<IOException> { bound.send(f.pcm) } }
            val call = f.calls.last()
            val body = Body(DUMMY_TOKEN.toByteArray())
            call.reply(code, body) {
                header("Location", "https://redirect.invalid/v1/audio/transcriptions")
                header("Retry-After", "0")
                header("WWW-Authenticate", "Bearer")
            }
            assertSanitized(running.await())
            assertTrue(body.closed)
            assertEquals(0, body.bytesRead)
            assertSanitized(assertFailsWith<IOException> { bound.send(f.pcm) })
            assertEquals(count + 1, f.calls.size)
            assertEquals(f.target.requestUrl, call.request().url.toString())
        }
    }

    @Test fun `factory enqueue and read failure details never escape but cancellation does`() = runTest {
        val f = Fixture()
        val factoryFailure = CloudDictationTransportAdapter.forTesting { throw IOException(DUMMY_TOKEN) }
        val bound = assertNotNull(factoryFailure.bind(f.target, BoundBearer(f.target, DUMMY_TOKEN)))
        assertSanitized(assertFailsWith<IOException> { bound.send(f.pcm) })
        val enqueueFailure = CloudDictationTransportAdapter.forTesting { request ->
            object : FakeCall(request) {
                override fun enqueue(responseCallback: Callback) = error(DUMMY_TOKEN)
            }
        }
        val notEnqueued = assertNotNull(enqueueFailure.bind(f.target, BoundBearer(f.target, DUMMY_TOKEN)))
        assertSanitized(assertFailsWith<IOException> { notEnqueued.send(f.pcm) })
        val factoryCancelled = CloudDictationTransportAdapter.forTesting { throw CancellationException() }
        val cancelled = assertNotNull(factoryCancelled.bind(f.target, BoundBearer(f.target, DUMMY_TOKEN)))
        assertFailsWith<CancellationException> { cancelled.send(f.pcm) }

        val callbackFailure = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<IOException> { f.bound().send(f.pcm) }
        }
        f.calls.last().fail(IOException("https://asr.invalid/path $DUMMY_TOKEN"))
        assertSanitized(callbackFailure.await())

        val readFailure = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<IOException> { f.bound().send(f.pcm) }
        }
        val body = Body(byteArrayOf(), readFailure = IOException(DUMMY_TOKEN))
        f.calls.last().reply(200, body)
        assertSanitized(readFailure.await())
        assertTrue(body.closed)
    }

    @Test fun `dedicated real-client settings disable follow ups but never create or invoke a real call`() {
        val client = CloudDictationTransportAdapter.dedicatedClient()
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertSame(Authenticator.NONE, client.authenticator)
        assertSame(Authenticator.NONE, client.proxyAuthenticator)
        assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        assertSame(Proxy.NO_PROXY, client.proxy)
        assertEquals(listOf(Protocol.HTTP_1_1), client.protocols)
        assertNull(client.cache)
        assertTrue(client.interceptors.isEmpty())
        assertTrue(client.networkInterceptors.isEmpty())
    }

    private class Fixture {
        val target = EffectiveRequest(
            providerId = "synthetic-provider",
            providerLabel = "Synthetic provider",
            routeKind = RouteKind.MODEL,
            modelOrOperation = "synthetic-model",
            requestUrl = "https://asr.invalid:8443/gateway/v1/audio/transcriptions",
            credentialIdentity = CredentialIdentity(),
            routeDiscriminator = OPENAI_MULTIPART,
        )
        val pcm = byteArrayOf(1, 2, 3, 4)
        val calls = mutableListOf<FakeCall>()
        val adapter = CloudDictationTransportAdapter.forTesting { FakeCall(it).also(calls::add) }
        fun bound(effective: EffectiveRequest = target) = assertNotNull(adapter.bind(effective, BoundBearer(effective, DUMMY_TOKEN)))
    }

    private open class FakeCall(private val prepared: Request) : Call {
        private var callback: Callback? = null
        private var cancelled = false
        override fun request() = prepared
        override fun isExecuted() = callback != null
        override fun isCanceled() = cancelled
        override fun cancel() { cancelled = true }
        override fun enqueue(responseCallback: Callback) {
            check(callback == null)
            callback = responseCallback
        }
        override fun execute(): Response = error("Only fake asynchronous calls")
        override fun clone(): Call = error("No replay")
        override fun timeout() = Timeout.NONE

        fun fail(error: IOException) = checkNotNull(callback).onFailure(this, error)
        fun reply(code: Int, json: String) = Body(json.toByteArray()).also { reply(code, it) }
        fun reply(code: Int, body: Body, headers: Response.Builder.() -> Unit = {}) {
            checkNotNull(callback).onResponse(this, Response.Builder().request(prepared).protocol(Protocol.HTTP_1_1)
                .message("synthetic status $DUMMY_TOKEN").code(code).body(body).apply(headers).build())
        }
    }

    private class Body(data: ByteArray, private val length: Long = -1, readFailure: IOException? = null) : ResponseBody() {
        var closed = false
        var bytesRead = 0
        private val buffer: BufferedSource = object : Source {
            private val payload = Buffer().write(data)
            override fun read(sink: Buffer, byteCount: Long): Long {
                check(!closed)
                if (readFailure != null) throw readFailure
                return payload.read(sink, byteCount).also { if (it > 0) bytesRead += it.toInt() }
            }
            override fun timeout() = Timeout.NONE
            override fun close() { closed = true }
        }.buffer()
        override fun source() = buffer
        override fun contentType(): MediaType? = null
        override fun contentLength() = length
    }

    private fun checkMultipart(request: Request, pcm: ByteArray, model: String?) {
        val original = pcm.copyOf()
        val body = assertNotNull(request.body)
        assertTrue(body.isOneShot())
        val type = assertNotNull(body.contentType())
        assertEquals("multipart", type.type)
        assertEquals("form-data", type.subtype)
        val marker = "--${assertNotNull(type.parameter("boundary"))}"
        val output = Buffer()
        body.writeTo(output)
        assertEquals(body.contentLength(), output.size)
        val modelPart = if (model == null) "" else "$marker\r\nContent-Disposition: form-data; name=\"model\"\r\n" +
            "Content-Length: ${model.length}\r\n\r\n$model\r\n"
        val envelope = modelPart + "$marker\r\nContent-Disposition: form-data; name=\"file\"; filename=\"utterance.wav\"\r\n" +
            "Content-Type: audio/wav\r\nContent-Length: ${44 + pcm.size}\r\n\r\n"
        assertEquals(envelope, output.readUtf8(envelope.length.toLong()))
        val wav = ByteBuffer.wrap(output.readByteArray(44)).order(ByteOrder.LITTLE_ENDIAN)
        fun chunk(size: Int) = ByteArray(size).also { wav.get(it) }.toString(Charsets.US_ASCII)
        assertEquals("RIFF", chunk(4))
        assertEquals(36 + pcm.size, wav.int)
        assertEquals("WAVEfmt ", chunk(8))
        assertEquals(16, wav.int)
        assertEquals(1.toShort(), wav.short)
        assertEquals(1.toShort(), wav.short)
        assertEquals(16_000, wav.int)
        assertEquals(32_000, wav.int)
        assertEquals(2.toShort(), wav.short)
        assertEquals(16.toShort(), wav.short)
        assertEquals("data", chunk(4))
        assertEquals(pcm.size, wav.int)
        assertContentEquals(original, output.readByteArray(pcm.size.toLong()))
        assertContentEquals(original, pcm)
        assertEquals("\r\n$marker--\r\n", output.readUtf8())
        assertSanitized(assertFailsWith<IOException> { body.writeTo(Buffer()) })
    }

    private fun assertSanitized(error: IOException) {
        assertEquals("Cloud dictation request failed", error.message)
        assertNull(error.cause)
        assertTrue(error.suppressed.isEmpty())
    }

    private companion object {
        const val DUMMY_TOKEN = "dummy-only-bearer"
    }
}
