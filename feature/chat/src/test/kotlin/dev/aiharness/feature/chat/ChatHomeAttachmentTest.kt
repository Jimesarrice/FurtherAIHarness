package dev.aiharness.feature.chat

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.theme.AiHarnessTheme
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatHomeAttachmentTest {
    @get:Rule val compose = createComposeRule()

    @OptIn(ExperimentalTestApi::class)
    @Test fun `document result shows attachment cancellation keeps draft and only send hands off the selected file`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val document = File(app.cacheDir, "synthetic-picker-source").apply { writeText("test bytes only") }
        val authority = "synthetic.chat.file"
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/pdf"
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                ParcelFileDescriptor.open(document, ParcelFileDescriptor.MODE_READ_ONLY)
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor =
                MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf("fixture.pdf")) }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("not used")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("not used")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("not used")
        }
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val uri = Uri.parse("content://$authority/test")
        val picker = PickerRegistry(app)
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = picker }
        val starts = mutableListOf<Pair<String, ChatAttachment?>>()
        val models = chatModelOptions(emptyList(), emptyList(), listOf(LocalChatModel("ready.gguf", "Ready")))
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    ChatHomeScreen({ text, attachment -> starts += text to attachment }, creating = false,
                        models = models, selectedModelId = models.single().modelEntityId, homeTouchGlowEnabled = false)
                }
            }
        }

        val text = "Keep this draft"
        val attach = compose.onNodeWithTag("home-attach")
        val remove = compose.onNodeWithText(app.getString(R.string.chat_attachment_remove))
        val send = compose.onNodeWithContentDescription(app.getString(R.string.chat_send))
        compose.onNode(hasSetTextAction()).performTextInput(text)
        assertTrue(attach.getUnclippedBoundsInRoot().right < send.getUnclippedBoundsInRoot().left)
        attach.performClick()
        compose.runOnIdle {
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.intent?.action)
            assertEquals(listOf("*/*"), picker.intent?.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
            picker.deliver(null)
            assertTrue(starts.isEmpty())
        }
        compose.onNodeWithText(text).assertIsDisplayed()
        remove.assertDoesNotExist()

        fun pickFile() {
            attach.performClick()
            compose.runOnIdle { picker.deliver(uri) }
            compose.waitUntilAtLeastOneExists(hasText("fixture.pdf", substring = true), 5_000)
            remove.assertIsDisplayed()
            compose.runOnIdle { assertTrue(starts.isEmpty()) }
        }
        pickFile()
        attach.performClick()
        compose.runOnIdle { picker.deliver(null) }
        remove.assertIsDisplayed().performClick().assertDoesNotExist()
        compose.onNodeWithText(text).assertIsDisplayed()
        compose.runOnIdle { assertTrue(starts.isEmpty()) }
        pickFile()
        send.performClick()
        compose.runOnIdle {
            val (sentText, selected) = starts.single()
            val copied = assertNotNull(selected)
            assertEquals(text, sentText)
            assertEquals("fixture.pdf", copied.name)
            assertEquals("application/pdf", copied.mimeType)
            assertNull(copied.media)
            assertEquals("test bytes only", File(copied.path).readText())
        }
    }

    private class PickerRegistry(private val app: Application) : ActivityResultRegistry() {
        var intent: Intent? = null
        private var code = -1

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            code = requestCode
            intent = contract.createIntent(app, input)
        }

        fun deliver(uri: Uri?) {
            assertTrue(dispatchResult(code, if (uri != null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                uri?.let { Intent().setData(it) }))
        }
    }
}
