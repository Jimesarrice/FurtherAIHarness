package dev.aiharness.device

import android.os.ParcelFileDescriptor
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.MainActivity
import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.agent.ToolInvoker
import dev.aiharness.ui.MediaProviderDocsDialog
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

internal const val H3_PROVIDER_DOC = "https://aistore.hztele.com.cn/ry-aistore-portal/docs/api/video-generation/minimax-h3"

@RunWith(AndroidJUnit4::class)
class MediaProviderDocsDeviceTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test(timeout = 100_000) fun importsAuthorizedProviderPageOnPhone() = runBlocking {
        val url = InstrumentationRegistry.getArguments().getString("provider_doc")
        assumeTrue(url == H3_PROVIDER_DOC)
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val entry = EntryPointAccessors.fromApplication(context, MediaAcceptanceEntryPoint::class.java)
        val session = "media-provider-document-verification"
        ParcelFileDescriptor.AutoCloseInputStream(instrument.uiAutomation.executeShellCommand(
            "am start -W -n ${context.packageName}/dev.aiharness.MainActivity"
        )).use { it.readBytes() }
        var activity: MainActivity? = null
        ui.waitUntil(12_000) {
            instrument.runOnMainSync {
                activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull()
            }
            activity != null
        }
        instrument.runOnMainSync { checkNotNull(activity).setContent { MediaProviderDocsDialog(session) } }
        ui.waitForIdle()
        val result = async(Dispatchers.IO) {
            entry.mediaDocs().definition.executor.executeWithContext(
                buildJsonObject { put("url", H3_PROVIDER_DOC) }.toString(),
                ToolInvoker { _, _ -> error("Unexpected tool") },
                ToolExecutionContext(session, "provider-doc-acceptance", "按授权接入文档修正：$H3_PROVIDER_DOC"),
            )
        }
        val preview = hasText("预览导入内容") and isEnabled()
        ui.waitUntil(36_000) { ui.onAllNodes(preview).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(preview).performClick()
        ui.waitUntil(12_000) { ui.onAllNodesWithText("确认导入").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("确认导入").performClick()
        val import = withTimeout(6_000) { result.await() }
        check(!import.isError) { import.content }
        val receipt = Json.parseToJsonElement(import.content).jsonObject
        val docs = receipt.s("documentation")
        check(receipt.s("document_url") == H3_PROVIDER_DOC && "POST /v1/video_generation" in docs &&
            "/v1/query/video_generation/{task_id}" in docs && "task.content.url" in docs && "768P" in docs && "16:9" in docs)
        check("Bearer sk-" !in docs)
        File(context.getExternalFilesDir(null), "media-catalog-acceptance/h3-document.json").apply {
            parentFile!!.mkdirs()
            writeText(receipt.toString())
        }
        Unit
    }
}
