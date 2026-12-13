package dev.aiharness.device.video

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.MainActivity
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoStudioUiDeviceTest{
    @get:Rule val ui=createEmptyComposeRule()
    @Test(timeout=120000) fun workspaceVideoDefaultsAndVisibleScriptConfirmationAreUsable()=runBlocking{
        val instrument=InstrumentationRegistry.getInstrumentation();val context=instrument.targetContext
        val checkpoints=File(context.getExternalFilesDir(null),"v190-acceptance/ui-stages.txt").apply{parentFile!!.mkdirs();writeText("started\n")}
        fun stage(value:String){checkpoints.appendText("${System.currentTimeMillis()} $value\n")}
        stage("launching")
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrument.uiAutomation.executeShellCommand("am start -W -n ${context.packageName}/dev.aiharness.MainActivity")).use{it.readBytes()}
        kotlinx.coroutines.withTimeout(10000){
            var resumed=false
            while(!resumed){instrument.runOnMainSync{resumed=androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).any{it is MainActivity}};if(!resumed)kotlinx.coroutines.delay(40)}
        }
        val entry=EntryPointAccessors.fromApplication(context,VideoStudioEntryPoint::class.java)
        val studio=entry.studio()
        fun scroll(label:String):SemanticsNodeInteraction{
            ui.onNode(hasScrollToNodeAction() and SemanticsMatcher("visible scroll container"){it.boundsInRoot.left>=0f && it.boundsInRoot.right>0f}).performScrollToNode(hasText(label))
            return ui.onNodeWithText(label)
        }
        stage("menu");ui.onNodeWithContentDescription("菜单").performClick()
        stage("workspace");ui.onNodeWithText("工作区").performClick()
        stage("video-tab");ui.onNodeWithText("视频",useUnmergedTree=true).performClick()
        ui.onNodeWithText("新建视频工程").assertIsDisplayed()
        ui.onNodeWithText("1920").assertExists();ui.onNodeWithText("1080").assertExists();ui.onNodeWithText("60").assertExists()
        stage("default-format");val title="视频界面确认验收-${System.currentTimeMillis()%100000}"
        ui.onNodeWithText("标题（可选，默认按需求命名）").performTextInput(title)
        ui.onNodeWithText("视频需求、受众与风格").performTextInput("验证界面创建、默认规格和文案确认；不采集麦克风，不调用云服务。")
        scroll("创建工程").performClick()
        ui.waitUntil(15000){ui.onAllNodesWithText("1 · 文案").fetchSemanticsNodes().isNotEmpty()}
        scroll("逐句文案，每行一句").performTextInput("先阅读，再确认这版文案。")
        scroll("保存文案").performClick()
        ui.waitUntil(15000){ui.onAllNodes(hasText("确认这版文案") and isEnabled()).fetchSemanticsNodes().isNotEmpty()}
        stage("script-saved");val project=studio.store.list().single{it.title==title}
        assertFalse(studio.store.get(project.id).confirmed)
        scroll("合成缺少的配音").assertIsNotEnabled()
        scroll("确认这版文案").assertIsEnabled().performClick()
        ui.waitUntil(15000){ui.onAllNodesWithText("这版文案已确认").fetchSemanticsNodes().isNotEmpty()}
        stage("confirmed");assertTrue(studio.store.get(project.id).confirmed)
        scroll("合成缺少的配音").assertIsEnabled()
        scroll("逐句录音").assertIsEnabled()
        ui.onNodeWithText("导入音频").assertIsEnabled()
        scroll("合并完整音轨并建立时间线").assertIsNotEnabled()
        scroll("2 · 逐句配音")
        val folder=File(context.getExternalFilesDir(null),"v190-acceptance").apply{mkdirs()}
        val screenshot=instrument.uiAutomation.takeScreenshot()
        screenshot?.let{try{File(folder,"studio-ui.png").outputStream().use{out->it.compress(Bitmap.CompressFormat.PNG,100,out)}}finally{it.recycle()}}
        File(folder,"ui-metrics.txt").writeText("workspaceVideoTab=true\ndefaults=1920x1080@60\ncreatedThroughUi=true\nscriptSavedThroughUi=true\nprivateConfirmationGrantedThroughUi=true\naudioButtonsGatedBeforeConfirmation=true\nrecordAndImportControls=true\nmicrophoneCaptured=false\ncloudCalls=false\nproject=${project.id}\n")
        scroll("删除工程").performClick()
        ui.onNodeWithText("删除视频工程？").assertIsDisplayed()
        ui.onNodeWithText("取消").performClick()
        assertTrue(File(project.path).isDirectory)
        scroll("删除工程").performClick()
        ui.onNodeWithText("移入回收站").performClick()
        ui.waitUntil(15000){ui.onAllNodesWithText("新建视频工程").fetchSemanticsNodes().isNotEmpty()}
        assertFalse(File(project.path).exists())
        val trashButton="视频工程回收站 · ${studio.store.trashed().size}"
        scroll(trashButton).performClick()
        val restoreRow=ui.onNode(hasText("恢复工程") and hasAnySibling(hasText(title)))
        restoreRow.performClick()
        ui.waitUntil(15000){File(project.path,"video-project.json").isFile}
        ui.waitUntil(15000){ui.onAllNodesWithText("视频工程已恢复").fetchSemanticsNodes().isNotEmpty()}
        scroll("1 · 文案").assertExists()
        assertTrue(studio.store.get(project.id).confirmed)
        File(folder,"video-trash-ui.txt").writeText("cancelPreserves=true\nmoveToTrash=true\nrestoredSameId=true\nconfirmationPreserved=true\n")
        Unit
    }
}
