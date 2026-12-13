package dev.aiharness.device

import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Opt-in real-model acceptance. Requires the imported Qwen4 bundle and local 32K selection. */
@RunWith(AndroidJUnit4::class)
class MobiInferChatDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test(timeout = 600_000)
    fun unicodeAndNear32kThroughActualChat() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("mobiinferAcceptance") == "true")
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "am start -W -n ${context.packageName}/dev.aiharness.MainActivity",
        )).use { it.readBytes() }
        fun visible(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        fun visibleExact(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        fun home() {
            if (visible("输入消息…")) compose.onNodeWithContentDescription("返回").performClick()
            compose.waitUntil(15_000) { visible("发消息开始新对话") }
        }
        fun send(prompt: String) {
            compose.onNode(hasSetTextAction()).performTextReplacement(prompt)
            compose.onNodeWithContentDescription("发送").performClick()
        }
        fun complete(timeout: Long) {
            compose.waitUntil(15_000) { visible("停止") || visible("结束：") }
            compose.waitUntil(timeout) { visible("结束：") }
            assertTrue("Expected normal completion", visible("结束：STOP"))
        }
        home()
        send("请用中文回答。只回复这行文字，保持原样：中文聊天正常，火箭🚀和笑脸😀。")
        complete(80_000)
        val expected = "中文聊天正常，火箭🚀和笑脸😀"
        assertTrue(visibleExact(expected) || visibleExact("$expected。"))
        val folder = File(context.filesDir, "mobiinfer-acceptance").apply { mkdirs() }
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            File(folder, "unicode.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        home()
        val prompt = buildString {
            append("Use the following archive. Read all three release notes.\n")
            append(" a".repeat(1200))
            append("\nRelease note for Alder Lock: the current release phrase is copper kite.\n")
            append(" a".repeat(13400))
            append("\nRelease note for Finch Pier: the current release phrase is marble fern.\n")
            append(" a".repeat(13000))
            append("\nRelease note for Otter Gate: the current release phrase is velvet lantern.\n")
            append(" a".repeat(3600))
            append("\nEnd of archive. What are the current release phrases for Alder Lock, Finch Pier, and Otter Gate, in that order? Reply with only the three exact phrases, separated by |.")
        }
        File(folder, "long-prompt.txt").writeText(prompt)
        send(prompt)
        complete(420_000)
        compose.onNodeWithText("copper kite|marble fern|velvet lantern").assertExists()
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            File(folder, "long-context.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        println("MobiInfer real UI acceptance passed unicode, supplementary characters and three-needle long-context retrieval.")
    }
}
