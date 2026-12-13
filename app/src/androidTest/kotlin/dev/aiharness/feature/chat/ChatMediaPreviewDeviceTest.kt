package dev.aiharness.feature.chat

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.SavedStateHandle
import android.os.ParcelFileDescriptor
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.MainActivity
import dev.aiharness.agent.*
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.engine.*
import dev.aiharness.core.session.InMemoryEventStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatMediaPreviewDeviceTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test(timeout = 45_000) fun generatedPixelsRemainVisibleWithToolDetailsCollapsed() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val workspace = File(context.filesDir, "agent-files").apply { mkdirs() }
        val file = File.createTempFile("real-preview-", ".png", workspace)
        val bitmap = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(220, 30, 84))
        try { file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
        val provider = ProviderEntity("preview-provider", "offline", "openai", "https://offline.example/v1", null, createdAt = 1)
        val model = ModelEntity("preview-model", provider.id, "offline-model", "离线脚本", addedAt = 1)
        val session = SessionEntity("preview-device", null, "预览验收", model.id, createdAt = 1, updatedAt = 1)
        val store = FakeChatStore(listOf(session), listOf(model), listOf(provider))
        val engine = ScriptedEngine(
            listOf(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("preview-call", "media_download", "{}")), StreamChunk.Finish(FinishReason.TOOL_CALLS)),
            listOf(StreamChunk.TextDelta(0, "这是已下载的预览。"), StreamChunk.Finish(FinishReason.STOP)),
        )
        val mediaTools = ChatToolRegistryFactory {
            ToolRegistry(listOf(ToolDefinition(ToolSchema("media_download", "fixture download", "{}"), true, executor = ToolExecutor {
                ToolResult("offline preview fixture",media=listOf(ChatMedia(file.path,"image/png",true)))
            })))
        }
        lateinit var modelView: ChatViewModel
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
            instrumentation.runOnMainSync {
                modelView = ChatViewModel(SavedStateHandle(mapOf("sessionId" to session.id)), store, FakeEngineFactory(engine), FakeLocalChatModelSource(), FakeDeepSeekChatTools(), mediaTools, InMemoryEventStore(), Dispatchers.IO)
                checkNotNull(activity).setContent { ChatScreen(session.id, viewModel = modelView) }
            }
                rule.waitUntil(10_000) { modelView.state.value.historyLoaded && modelView.state.value.models.isNotEmpty() && modelView.state.value.session!=null }
                rule.runOnIdle { assertTrue(modelView.send("显示真实本地图像")) }
                rule.waitUntil(12_000) { !modelView.state.value.running && modelView.state.value.messages.any{it.content=="这是已下载的预览。"} }
                val previewLabel = context.getString(R.string.chat_refine_image_preview)
                val preview = rule.onNodeWithContentDescription(previewLabel, useUnmergedTree = true)
                rule.waitUntil(10_000) {
                    if(rule.onAllNodesWithContentDescription(previewLabel, useUnmergedTree=true).fetchSemanticsNodes().isEmpty()) false
                    else runCatching {
                        val pixels=preview.captureToImage().toPixelMap()
                        val center=pixels[pixels.width/2,pixels.height/2]
                        center.red > .75f && center.green < .25f && center.blue in .2f..0.45f
                    }.getOrDefault(false)
                }
                rule.onNodeWithText("导出到目录").assertExists()
                rule.onNodeWithText("offline preview fixture").assertDoesNotExist()
                rule.onAllNodesWithContentDescription("从此回复创建分支").assertCountEquals(1)
                rule.onNodeWithContentDescription(context.getString(R.string.chat_details)).performClick()
                rule.onNodeWithContentDescription(context.getString(R.string.chat_collapse)).assertExists()
                rule.onNodeWithContentDescription(context.getString(R.string.chat_collapse)).performClick()
                preview.assertExists()
                rule.runOnIdle { modelView.disposeRuntime() }
        } finally { file.delete() }
    }
}
