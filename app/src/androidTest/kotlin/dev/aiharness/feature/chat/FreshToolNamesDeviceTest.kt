package dev.aiharness.feature.chat

import android.os.ParcelFileDescriptor
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.MainActivity
import dev.aiharness.agent.ToolRegistry
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.engine.Role
import dev.aiharness.core.session.MessageProjection
import dev.aiharness.device.MediaAcceptanceEntryPoint
import dev.aiharness.engine.cloud.OpenAiCompatAdapter
import dev.aiharness.engine.cloud.OpenAiCompatConfig
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FreshToolNamesDeviceTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test(timeout = 45_000) fun freshChatRendersRegistryNameNotTransportId() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val entry = EntryPointAccessors.fromApplication(context.applicationContext, MediaAcceptanceEntryPoint::class.java)
        val provider = ProviderEntity("tool-fixture-provider", "Tool fixture", "openai", "https://offline.example/v1", null, createdAt = 1)
        val model = ModelEntity("tool-fixture-model", provider.id, "tool-fixture", "Tool fixture", addedAt = 1)
        val session = runBlocking { entry.sessions().create("工具名验收") }
        val store = FakeChatStore(listOf(session.copy(modelRef = model.id)), listOf(model), listOf(provider))
        val requests = ConcurrentLinkedQueue<JsonObject>()
        val id = "invoke_dev112"
        val tool = "device_info"
        val reply = "离线工具名验收完成。"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Buffer().apply { checkNotNull(request.body).writeTo(this) }.readUtf8()
            requests += Json.parseToJsonElement(body).jsonObject
            val delta = if (requests.size == 1) {
                """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$tool","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
            } else """{"choices":[{"index":0,"delta":{"content":"$reply"},"finish_reason":"stop"}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("data: $delta\n\ndata: [DONE]\n\n".toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        var modelView: ChatViewModel? = null
        try {
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("am start -W -n ${context.packageName}/dev.aiharness.MainActivity")).use { it.readBytes() }
            var activity: MainActivity? = null
            rule.waitUntil(10_000) {
                instrumentation.runOnMainSync {
                    activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().singleOrNull()
                }
                activity != null
            }
            val registry = ChatToolRegistryFactory { budget ->
                ToolRegistry(listOf(entry.chatToolRegistry().create(budget).all().single { it.name == tool }))
            }
            val engine = OpenAiCompatAdapter(OpenAiCompatConfig(baseUrl = provider.baseUrl, chatCompletionsOnly = true), client)
            instrumentation.runOnMainSync {
                val vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to session.id)), store, FakeEngineFactory(engine), FakeLocalChatModelSource(), FakeDeepSeekChatTools(), registry, entry.events(), Dispatchers.IO)
                modelView = vm
                checkNotNull(activity).setContent { ChatScreen(session.id, viewModel = vm) }
            }
            val vm = checkNotNull(modelView)
            rule.waitUntil(10_000) { vm.state.value.historyLoaded && vm.state.value.models.isNotEmpty() && vm.state.value.session != null }
            assertTrue(entry.events().events(session.id).isEmpty())
            rule.runOnIdle { assertTrue(vm.send("核对本轮工具名称。")) }
            rule.waitUntil(12_000) { !vm.state.value.running || vm.state.value.approval != null }
            val final = vm.state.value
            val log = entry.events().events(session.id)
            assertTrue("requests=${requests.size}, error=${final.error}: ${final.errorDetail}, approval=${final.approval?.toolName}, finish=${final.finishReason}, events=${log.map { it.event::class.simpleName }}", final.messages.any { it.content == reply })
            rule.onAllNodes(androidx.compose.ui.test.hasContentDescription(context.getString(R.string.chat_details))).onFirst().performClick()
            rule.onNodeWithText(context.getString(R.string.chat_tool_done, tool)).assertExists()
            rule.onNodeWithText(id, substring = true).assertDoesNotExist()
            val saved = MessageProjection.deriveMessages(entry.events().events(session.id))
            val call = saved.flatMap { it.toolCalls }.single()
            assertEquals(tool, call.name)
            assertEquals(id, call.id)
            val result = saved.single { it.role == Role.TOOL }
            assertEquals(id, result.toolCallId)
            assertFalse(result.toolResultIsError)
            assertEquals(2, requests.size)
            val schema = requests.first().getValue("tools").jsonArray.single().jsonObject.getValue("function").jsonObject
            assertEquals(tool, schema.getValue("name").jsonPrimitive.content)
            println("Fresh Android chat rendered $tool, persisted the semantic name and kept the opaque call ID separate.")
        } finally {
            instrumentation.runOnMainSync { modelView?.disposeRuntime() }
            runBlocking { entry.sessions().delete(session.id) }
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
}
