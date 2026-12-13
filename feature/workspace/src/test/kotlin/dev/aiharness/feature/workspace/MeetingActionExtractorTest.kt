package dev.aiharness.feature.workspace

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.settings.ProviderGenerationOptions
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.workspace.MeetingActionParseException
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal fun syntheticActionConfiguration(
    host: String = "https://endpoint.invalid/v1",
    model: String = "synthetic-model",
    key: String = "synthetic-key",
) = MeetingActionConfiguration(
    ModelEntity("model-row", "provider-row", model, "Synthetic model", addedAt = 0),
    ProviderEntity("provider-row", "Synthetic provider", "openai", host, "synthetic-ref", createdAt = 0),
    key,
)

internal fun actionResponse(snapshot: MeetingTranscriptSnapshot, empty: Boolean = false): String =
    """{"version":1,"source":{"meetingId":"${snapshot.source.meetingId}","transcriptSha256":"${snapshot.source.transcriptSha256}"},"candidates":${if (empty) "[]" else """[{"kind":"todo","title":"Synthetic task","assigneeText":null,"timeText":"Friday","uncertainties":["Owner missing"],"evidence":[{"startUtf16":0,"endUtf16":4,"quote":"Plan"}]}]"""}}"""

@OptIn(ExperimentalCoroutinesApi::class)
class MeetingActionExtractorTest {
    private val snapshot = MeetingTranscriptSnapshot.capture(MeetingView("synthetic", "Not sent title", "Plan on Friday.\r\n\"Original\" \\ text 😀", "Not sent minutes"))
    private var configuration = syntheticActionConfiguration()
    private val requests = mutableListOf<GenerateRequest>()
    private val engineConfigurations = mutableListOf<MeetingActionConfiguration>()
    private var output: suspend kotlinx.coroutines.flow.FlowCollector<StreamChunk>.() -> Unit = {
        emit(StreamChunk.TextDelta(0, actionResponse(snapshot)))
        emit(StreamChunk.Finish(FinishReason.STOP))
    }
    private val extractor = StreamingMeetingActionExtractor(
        MeetingActionConfigurationSource { configuration },
        MeetingActionEngineFactory { bound ->
            engineConfigurations += bound
            object : CompletionEngine {
                override val id = "fake-only"
                override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow {
                    requests += request
                    output()
                }
                override suspend fun stop() = Unit
            }
        },
    )

    @Test fun `preparation displays exact target without engine creation or generation`() = runTest {
        configuration = syntheticActionConfiguration("http://192.168.1.2:8080/custom/v1")
        val prepared = extractor.prepare()
        assertEquals(MeetingActionTarget("Synthetic provider", "synthetic-model", "http://192.168.1.2:8080"), prepared.target)
        assertTrue(requests.isEmpty())
        assertTrue(engineConfigurations.isEmpty())
        assertFalse(prepared.target.toString().contains("synthetic-key"))
    }

    @Test fun `confirmed request uses shown target and exact original without title minutes history or tools`() = runTest {
        val bound = configuration
        val prepared = extractor.prepare()
        val result = prepared.extract(snapshot)
        assertTrue(engineConfigurations.single() === bound)
        assertEquals(prepared.target.modelId, requests.single().model)
        assertEquals(snapshot.source, result.source)
        val request = requests.single()
        assertTrue(request.tools.isEmpty())
        assertTrue(request.imagePaths.isEmpty())
        assertEquals(2, request.messages.size)
        assertEquals("{\"source\":{\"meetingId\":\"synthetic\",\"transcriptSha256\":\"${snapshot.source.transcriptSha256}\"}," +
            "\"transcript\":\"Plan on Friday.\\r\\n\\\"Original\\\" \\\\ text 😀\"}", request.messages.last().content)
        assertContains(request.messages.first().content, "\"version\":1")
        assertFalse(request.messages.any { "Not sent" in it.content })
    }

    @Test fun `changes to the cloud target or its generation settings reject before engine creation`() = runTest {
        val original = configuration
        val changed = listOf(
            syntheticActionConfiguration(model = "another-model"),
            syntheticActionConfiguration(host = "https://other.invalid/v1"),
            syntheticActionConfiguration(key = "replaced-synthetic-key"),
            MeetingActionConfiguration(original.model.copy(enabled = false), original.provider, original.apiKey),
            MeetingActionConfiguration(original.model, original.provider.copy(name = "Renamed provider"), original.apiKey),
            MeetingActionConfiguration(original.model, original.provider.copy(keyRef = "other-ref"), original.apiKey),
            MeetingActionConfiguration(original.model, original.provider.copy(headersJson = "{\"synthetic\":true}"), original.apiKey),
            MeetingActionConfiguration(original.model, original.provider.copy(apiType = ProviderRepository.API_OPENAI_RESPONSES), original.apiKey),
            MeetingActionConfiguration(original.model, original.provider.copy(generationOptions = ProviderGenerationOptions(temperature = 0f)), original.apiKey),
        )
        changed.forEach { next ->
            configuration = original
            val prepared = extractor.prepare()
            configuration = next
            val error = assertFailsWith<MeetingActionExtractionException> { prepared.extract(snapshot) }
            assertEquals(MeetingActionError.CONFIGURATION_CHANGED, error.reason)
        }
        assertTrue(engineConfigurations.isEmpty())
        assertTrue(requests.isEmpty())
    }

    @Test fun `empty candidate array is a successful parsed result`() = runTest {
        output = { emit(StreamChunk.TextDelta(0, actionResponse(snapshot, empty = true))); emit(StreamChunk.Finish(FinishReason.STOP)) }
        assertTrue(extractor.prepare().extract(snapshot).candidates.isEmpty())
        assertEquals(1, requests.size)
    }

    @Test fun `length error cancelled and tool finish reject even complete valid JSON without retry`() = runTest {
        listOf(FinishReason.LENGTH, FinishReason.ERROR, FinishReason.CANCELLED, FinishReason.TOOL_CALLS).forEach { finish ->
            output = { emit(StreamChunk.TextDelta(0, actionResponse(snapshot))); emit(StreamChunk.Finish(finish)) }
            assertFailsWith<IllegalStateException> { extractor.prepare().extract(snapshot) }
        }
        assertEquals(4, requests.size)
    }

    @Test fun `stream error rejects valid accumulated data and never retries`() = runTest {
        output = {
            emit(StreamChunk.TextDelta(0, actionResponse(snapshot)))
            emit(StreamChunk.Error(LlmFailure(LlmErrorCode.NETWORK, "Synthetic failure", retryable = true)))
        }
        assertFailsWith<IllegalStateException> { extractor.prepare().extract(snapshot) }
        assertEquals(1, requests.size)
    }

    @Test fun `blank missing finish duplicate finish and stream exception all fail`() = runTest {
        val outputs: List<suspend kotlinx.coroutines.flow.FlowCollector<StreamChunk>.() -> Unit> = listOf(
            { emit(StreamChunk.TextDelta(0, "  ")); emit(StreamChunk.Finish(FinishReason.STOP)) },
            { emit(StreamChunk.TextDelta(0, actionResponse(snapshot))) },
            { emit(StreamChunk.Finish(FinishReason.STOP)); emit(StreamChunk.Finish(FinishReason.STOP)) },
            { error("Synthetic exception") },
        )
        outputs.forEach { next ->
            output = next
            assertFailsWith<IllegalStateException> { extractor.prepare().extract(snapshot) }
        }
        assertEquals(outputs.size, requests.size)
    }

    @Test fun `malformed fenced wrong source and bad evidence are delegated to strict parser`() = runTest {
        val valid = actionResponse(snapshot)
        listOf(valid.dropLast(1), "```json\n$valid\n```", valid.replace("\"version\":1", "\"version\":1,\"version\":1"),
            valid.replace("\"quote\":\"Plan\"", "\"quote\":\"Fake\""),
            valid.replace(snapshot.source.transcriptSha256, "0".repeat(64))).forEach { raw ->
            output = { emit(StreamChunk.TextDelta(0, raw)); emit(StreamChunk.Finish(FinishReason.STOP)) }
            assertFailsWith<MeetingActionParseException> { extractor.prepare().extract(snapshot) }
        }
        assertEquals(5, requests.size)
    }

    @Test fun `cancelling collection does not return candidates or retry`() = runTest {
        val started = CompletableDeferred<Unit>()
        var cancelled = false
        output = {
            started.complete(Unit)
            try { kotlinx.coroutines.awaitCancellation() } finally { cancelled = true }
        }
        var returned = false
        val job = launch { extractor.prepare().extract(snapshot); returned = true }
        runCurrent()
        assertTrue(started.isCompleted)
        job.cancelAndJoin()
        assertTrue(cancelled)
        assertFalse(returned)
        assertEquals(1, requests.size)
    }

    @Test fun `extraction clients disable retry and redirects while preserving adapter timeout and TLS defaults`() {
        val templates = listOf(
            dev.aiharness.engine.cloud.AnthropicAdapter.buildClient(dev.aiharness.engine.cloud.AnthropicConfig("https://endpoint.invalid/v1")),
            dev.aiharness.engine.cloud.OpenAiCompatAdapter.buildClient(dev.aiharness.engine.cloud.OpenAiCompatConfig("https://endpoint.invalid/v1")),
        )
        templates.forEach { template ->
            val client = meetingActionClient(template)
            assertFalse(client.retryOnConnectionFailure)
            assertFalse(client.followRedirects)
            assertFalse(client.followSslRedirects)
            assertEquals(template.connectTimeoutMillis, client.connectTimeoutMillis)
            assertEquals(template.readTimeoutMillis, client.readTimeoutMillis)
            assertEquals(template.writeTimeoutMillis, client.writeTimeoutMillis)
            assertEquals(template.sslSocketFactory, client.sslSocketFactory)
            assertEquals(template.hostnameVerifier, client.hostnameVerifier)
            assertEquals(template.connectionSpecs, client.connectionSpecs)
            assertEquals(template.certificatePinner, client.certificatePinner)
            assertTrue(template.retryOnConnectionFailure)
        }
    }

    @Test fun `request interceptor wraps actual POST as one shot without network`() {
        val body = "synthetic-body".toRequestBody("application/json".toMediaType())
        val request = okhttp3.Request.Builder().url("https://endpoint.invalid/v1/messages")
            .header("Authorization", "Bearer synthetic-auth").post(body).build()
        val client = meetingActionClient(okhttp3.OkHttpClient())
        var captured: okhttp3.Request? = null
        val chain = java.lang.reflect.Proxy.newProxyInstance(okhttp3.Interceptor.Chain::class.java.classLoader,
            arrayOf(okhttp3.Interceptor.Chain::class.java)) { _, method, args ->
            when (method.name) {
                "request" -> request
                "proceed" -> {
                    captured = args!![0] as okhttp3.Request
                    okhttp3.Response.Builder().request(captured!!).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("fake")
                        .body("".toResponseBody()).build()
                }
                else -> error("Network or unexpected chain access: ${method.name}")
            }
        } as okhttp3.Interceptor.Chain
        client.interceptors.last().intercept(chain).close()
        val wrapped = requireNotNull(captured)
        assertTrue(requireNotNull(wrapped.body).isOneShot())
        assertFalse(body.isOneShot())
        assertEquals(request.url, wrapped.url)
        assertEquals(request.headers, wrapped.headers)
        assertEquals(body.contentType(), wrapped.body!!.contentType())
        assertEquals(body.contentLength(), wrapped.body!!.contentLength())
        val buffer = okio.Buffer()
        wrapped.body!!.writeTo(buffer)
        assertEquals("synthetic-body", buffer.readUtf8())
    }

    @Test fun `origin display never guesses locality and refuses secret-bearing URLs`() {
        listOf("https://example.invalid/custom" to "https://example.invalid", "http://localhost:11434/v1" to "http://localhost:11434",
            "https://[fd00::1]:8443/v1" to "https://[fd00::1]:8443").forEach { (url, expected) ->
            assertEquals(expected, meetingActionEndpointHost(url))
        }
        listOf("https://user:synthetic@example.invalid/v1", "https://example.invalid/v1?key=synthetic", "https://example.invalid/#synthetic",
            "not-a-url", "file:///tmp/test", "https://example.invalid:0/v1").forEach { url ->
            val failure = assertFailsWith<MeetingActionExtractionException> { meetingActionEndpointHost(url) }
            assertEquals(MeetingActionError.TARGET_UNAVAILABLE.name, failure.message)
        }
    }
}
