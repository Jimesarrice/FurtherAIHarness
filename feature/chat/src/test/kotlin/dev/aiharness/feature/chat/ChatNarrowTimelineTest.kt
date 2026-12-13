package dev.aiharness.feature.chat

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.ui.theme.ThemeMode
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatNarrowTimelineTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `narrow transcript retains thought tool order and answer and writes native PNG`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val firstThought = "Check the first local result."
        val secondThought = "Check whether approval is required."
        val answer = "The first file is unavailable. The second action is waiting for your approval before it can proceed."
        val thinking = mutableStateOf(firstThought)
        val firstTool = ToolCardUi("a", "read_first", "{}", "The file is missing", isError = true)
        val secondTool = ToolCardUi("b", "review_second", "{}")
        val title = app.getString(R.string.chat_refine_tools, 2)
        val status = listOf(app.getString(R.string.chat_refine_tools_approval, 1), app.getString(R.string.chat_refine_tools_failed, 1))
            .joinToString(" · ")
        lateinit var root: View
        var disclosures = 0
        compose.setContent {
            AiHarnessTheme(mode = ThemeMode.LIGHT) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    root = LocalView.current
                    Column(Modifier.width(320.dp).background(chatColors().paper).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LiveTimelinePart(TimelinePart.Text(thinking.value, reasoning = true), activeReasoning = true,
                            onDisclosure = { disclosures++ })
                        LiveTimelinePart(TimelinePart.Tools(listOf(firstTool, secondTool)),
                            approval = ApprovalPrompt(secondTool.callId, secondTool.name, "{}"))
                        LiveTimelinePart(TimelinePart.Text(secondThought, reasoning = true))
                        LiveTimelinePart(TimelinePart.Text(answer))
                    }
                }
            }
        }

        val thinkingHeader = compose.onNodeWithText(app.getString(R.string.chat_refine_thinking), useUnmergedTree = true)
        val historyHeader = compose.onNodeWithText(app.getString(R.string.chat_refine_thought), useUnmergedTree = true)
        val toolHeader = compose.onNodeWithText(title, useUnmergedTree = true)
        val reply = compose.onNodeWithText(answer).assertIsDisplayed()
        compose.onNodeWithText(firstThought).assertDoesNotExist()
        compose.onNodeWithText(secondThought).assertDoesNotExist()
        compose.onNodeWithText(status, useUnmergedTree = true).assertIsDisplayed()
        assertTrue(thinkingHeader.getUnclippedBoundsInRoot().bottom < toolHeader.getUnclippedBoundsInRoot().top)
        assertTrue(toolHeader.getUnclippedBoundsInRoot().bottom < historyHeader.getUnclippedBoundsInRoot().top)
        assertTrue(historyHeader.getUnclippedBoundsInRoot().bottom < reply.getUnclippedBoundsInRoot().top)
        assertTrue(reply.getUnclippedBoundsInRoot().right <= 304.dp)

        compose.onNodeWithText(app.getString(R.string.chat_refine_thinking)).performClick()
        compose.onNodeWithText(firstThought).assertIsDisplayed()
        compose.onNodeWithText(secondThought).assertDoesNotExist()
        compose.runOnIdle { thinking.value = "$firstThought Read the result." }
        compose.onNodeWithText("$firstThought Read the result.").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, disclosures) }

        compose.onNodeWithContentDescription(app.getString(R.string.chat_details)).performClick()
        val first = compose.onNodeWithText(firstTool.name, useUnmergedTree = true).assertIsDisplayed()
        val second = compose.onNodeWithText(secondTool.name, useUnmergedTree = true).assertIsDisplayed()
        assertTrue(first.getUnclippedBoundsInRoot().bottom < second.getUnclippedBoundsInRoot().top)
        compose.onNodeWithText(firstTool.name).performClick()
        compose.onNodeWithText(firstTool.result!!).assertIsDisplayed()
        reply.assertIsDisplayed()

        compose.runOnIdle { writeFixture(root) }
    }

    @Test
    fun `markdown shows external consent and blocks unbound local images`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val unboundImage = File(app.filesDir, "private image.png").toURI().toASCIIString()
        compose.setContent {
            AiHarnessTheme {
                Column(Modifier.width(320.dp)) {
                    ChatReplyText("![remote](https://images.example.test/photo.png)\n\n![private]($unboundImage)")
                }
            }
        }
        compose.onNodeWithText(app.getString(R.string.chat_refine_image_external, "images.example.test")).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.chat_refine_image_load)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.chat_refine_image_unavailable)).assertIsDisplayed()
        compose.onNodeWithContentDescription("remote").assertDoesNotExist()
        compose.onNodeWithContentDescription("private").assertDoesNotExist()
    }

    private fun writeFixture(view: View) {
        val workingDirectory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        val module = generateSequence(workingDirectory) { it.parentFile }
            .map { if (it.resolve("feature/chat/build.gradle.kts").isFile) it.resolve("feature/chat") else it }
            .first { it.name == "chat" && it.resolve("build.gradle.kts").isFile }
        val report = module.resolve("build/reports/chat-rendering/narrow-timeline.png")
        val reportDirectory = requireNotNull(report.parentFile)
        require(reportDirectory.isDirectory || reportDirectory.mkdirs())
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(android.graphics.Color.WHITE)
            view.draw(Canvas(bitmap))
            report.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }
}
