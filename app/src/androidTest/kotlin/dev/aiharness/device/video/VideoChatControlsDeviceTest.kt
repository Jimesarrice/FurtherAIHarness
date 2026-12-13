package dev.aiharness.device.video

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.agent.ToolInvoker
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.Assert.*

@RunWith(AndroidJUnit4::class)
class VideoChatControlsDeviceTest{
    @get:Rule val ui=createEmptyComposeRule()
    @Test(timeout=120000) fun chatNativeConfirmationRecordingAndImportControls()=runBlocking{
        val instrument=InstrumentationRegistry.getInstrumentation();val context=instrument.targetContext
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrument.uiAutomation.executeShellCommand("am start -W -f 0x10008000 -n ${context.packageName}/dev.aiharness.MainActivity")).use{it.readBytes()}
        val ep=EntryPointAccessors.fromApplication(context,VideoStudioEntryPoint::class.java)
        ui.waitUntil(15000){ep.chatInteraction().uiAttached}
        val p=ep.studio().store.script(ep.studio().store.create("对话原生控件验收","不采集麦克风、不调用云端").id,listOf("请在对话中确认这句文案。"))
        val tools=ep.tools().definitions.associateBy{it.name}
        val scope=ToolExecutionContext("native-chat-ui","input-one","请确认当前文案")
        val invoker=ToolInvoker{_,_->error("unexpected nested call")}
        fun args()=buildJsonObject{put("project",p.id);put("sentence","s1")}.toString()
        val folder=File(context.getExternalFilesDir(null),"v190-acceptance").apply{mkdirs()}
        fun capture(name:String){instrument.uiAutomation.takeScreenshot()?.let{image->try{File(folder,name).outputStream().use{image.compress(Bitmap.CompressFormat.PNG,100,it)}}finally{image.recycle()}}}
        val confirm=async(Dispatchers.IO){tools.getValue("video_script_confirm").executor.executeWithContext(buildJsonObject{put("project",p.id);put("revision",p.revision);put("script_digest",p.scriptDigest)}.toString(),invoker,scope)}
        ui.waitUntil(15000){ui.onAllNodesWithText("确认视频文案 · ${p.title}").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText(p.script,substring=true).assertIsDisplayed();capture("chat-confirmation-ui.png")
        ui.onNodeWithText("确认这版文案").performClick()
        assertFalse(confirm.await().isError);assertTrue(ep.studio().store.get(p.id).confirmed)
        val recording=async(Dispatchers.IO){tools.getValue("video_audio_record").executor.executeWithContext(args(),invoker,scope.copy(turnId="input-two",userText="逐句录音"))}
        ui.waitUntil(15000){ui.onAllNodesWithText("为视频逐句录音").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("开始录音").assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithText("正在录音…").assertDoesNotExist();capture("chat-recording-ui.png")
        ui.onNodeWithText("取消").performClick()
        assertEquals("CANCELLED_BY_USER",Json.parseToJsonElement(recording.await().content).jsonObject.text("status"))
        assertTrue(ep.studio().store.get(p.id).sentences.all{it.audio.isBlank()})
        val importing=async(Dispatchers.IO){tools.getValue("video_audio_import").executor.executeWithContext(args(),invoker,scope.copy(turnId="input-three",userText="导入音频"))}
        ui.waitUntil(15000){ui.onAllNodesWithText("导入逐句配音").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("选择音频文件").assertIsDisplayed().assertIsEnabled();ui.onNodeWithText("取消").performClick()
        assertEquals("CANCELLED_BY_USER",Json.parseToJsonElement(importing.await().content).jsonObject.text("status"))
        assertTrue(ep.studio().store.get(p.id).sentences.all{it.audio.isBlank()})
        File(folder,"chat-controls-metrics.txt").writeText("nativeDraftConfirmation=true\nrecordControlsInChat=true\nrecordingNotStartedAutomatically=true\nrecordCancelNoImport=true\nimportControlsInChat=true\nimportCancelNoTask=true\nworkspacePageRequired=false\nmicrophoneCaptured=false\ncloudCalls=false\nproject=${p.id}\n")
    }
}
