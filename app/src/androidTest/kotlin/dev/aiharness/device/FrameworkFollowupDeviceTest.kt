package dev.aiharness.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.agent.AgentEvent
import dev.aiharness.agent.AgentLoop
import dev.aiharness.agent.ApprovalGate
import dev.aiharness.agent.ApprovalMode
import dev.aiharness.agent.PromptAssembler
import dev.aiharness.agent.SearchBudget
import dev.aiharness.agent.ToolRegistry
import dev.aiharness.core.engine.Assistant
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.engine.cloud.OpenAiCompatAdapter
import dev.aiharness.engine.cloud.OpenAiCompatConfig
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FrameworkFollowupDeviceTest {
    private fun entry() = EntryPointAccessors.fromApplication(
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext,
        MediaAcceptanceEntryPoint::class.java,
    )

    @Test fun freshSessionKeepsSemanticToolNamesSeparateFromCallIds() = runBlocking {
        val entry = entry()
        val host = entry.mediaHostTools()
        val expectedNames = setOf("device_info", "web_search", "index_status", "cloud_quota_status", "video_voice_settings", "media_service_info", "termux_status")
        val appTools = entry.chatToolRegistry().create(SearchBudget()).all()
        assertTrue(appTools.none { it.name.startsWith("invoke_dev") })
        val tools = ToolRegistry(appTools.filter { it.name in expectedNames }.map(host::decorate))
        assertEquals(expectedNames, tools.all().map { it.name }.toSet())
        val captured = ConcurrentLinkedQueue<JsonObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Buffer().apply { checkNotNull(request.body).writeTo(this) }.readUtf8()
            captured += Json.parseToJsonElement(body).jsonObject
            val delta = if (captured.size == 1) {
                """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"invoke_dev112","type":"function","function":{"name":"device_info","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
            } else """{"choices":[{"index":0,"delta":{"content":"checked"},"finish_reason":"stop"}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("data: $delta\n\ndata: [DONE]\n\n".toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val engine = OpenAiCompatAdapter(OpenAiCompatConfig(baseUrl = "https://model.example.invalid/v1", chatCompletionsOnly = true), client)
        val system = PromptAssembler().assemble(Assistant("fixture", "Fixture", "Read device information.", toolSet = expectedNames))
        val request = GenerateRequest(
            model = "fixture", messages = listOf(system, ChatMessage(Role.USER, "Check this device")),
            sessionId = UUID.randomUUID().toString(), tools = tools.schemas(),
        )
        try {
            val events = AgentLoop(engine, tools, approval = ApprovalGate(mode = { ApprovalMode.AUTOMATIC }))
                .run(request).toList()
            val executed = events.filterIsInstance<AgentEvent.ToolExecuted>().single()
            assertEquals("device_info", executed.call.name)
            assertEquals("invoke_dev112", executed.call.id)
            assertTrue(!executed.result.isError)
            val requests = captured.toList()
            assertEquals(2, requests.size)
            val names = requests.first().getValue("tools").jsonArray.map { it.jsonObject.getValue("function").jsonObject.s("name") }
            assertEquals(expectedNames, names.toSet())
            val prompt = requests.first().getValue("messages").jsonArray.first().jsonObject.s("content")
            assertTrue(names.all { it in prompt })
            assertTrue("invoke_dev112" !in prompt)
            val messages = requests.last().getValue("messages").jsonArray.map { it.jsonObject }
            val assistant = messages.single { it.s("role") == "assistant" }
            val call = assistant.getValue("tool_calls").jsonArray.single().jsonObject
            assertEquals("device_info", call.getValue("function").jsonObject.s("name"))
            assertEquals("invoke_dev112", messages.single { it.s("role") == "tool" }.s("tool_call_id"))
            println("on-device request tools: ${names.joinToString()}")
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test fun configuredHangzhouVideoTemplatesPreviewWithoutGeneration() = runBlocking {
        val host = entry().mediaHostTools()
        val info = host.mediaConfiguration()
        assumeTrue(java.net.URI(info.s("origin")).host == "aistore.hztele.com.cn" && info["enabled"] == JsonPrimitive(true))
        val preview = host.definitions().single { it.name == "media_request_preview" }.executor
        val modes = info.getValue("mode_status").jsonObject
        for (mode in listOf("t2v", "r2v")) {
            val state = modes.getValue(mode).jsonObject
            assertEquals(JsonPrimitive(true), state["route_configured"])
            assumeTrue(state.s("model") == "cdance2.5")
            val references = if (mode == "r2v") ",\"references\":[{\"type\":\"reference_image\",\"url\":\"https://assets.example.invalid/cat.jpg\"}]" else ""
            val result = preview.execute("""{"mode":"$mode","prompt":"A cat rolls a yarn ball"$references}""")
            assertTrue(!result.isError)
            val body = Json.parseToJsonElement(result.content).jsonObject
            assertEquals("https://aistore.hztele.com.cn/v1/contents/generations/tasks", body.s("url"))
            assertEquals(if (mode == "t2v") 1 else 2, body.getValue("body").jsonObject.getValue("content").jsonArray.size)
            println("configured media preview: $mode ${body.s("model")} ${body.s("url")}, model_listed=${state["model_listed"]}")
        }
    }

    @Test fun automaticNarrationUsesReadyLocalVoiceWithoutCloud() = runBlocking {
        val entry = entry()
        val before = entry.mediaHostTools().voiceConfiguration()
        println("configured voice: ${before.s("backend")}/${before.s("provider_selection")}, effective=${before.s("effective_backend")}, source=${before.s("selection_source")}, state=${before.s("configuration_state")}")
        assumeTrue(before.s("selection_source") == "local_fallback")
        assertEquals("", before.s("provider_id"))
        assertTrue(entry.speech().isAvailable())
        val wave = entry.speech().synthesize("你好。", null)
        assertTrue(wave.size > 44 && wave.copyOfRange(0, 4).decodeToString() == "RIFF")
        assertEquals(before, entry.mediaHostTools().voiceConfiguration())
        println("automatic on-device narration generated ${wave.size} WAV bytes")
    }
}
