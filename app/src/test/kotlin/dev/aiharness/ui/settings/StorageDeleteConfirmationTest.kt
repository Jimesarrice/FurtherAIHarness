package dev.aiharness.ui.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.aiharness.core.engine.ReadAloudCache
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.navigation.Destination
import dev.aiharness.ui.createRobolectricComposeRule
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StorageDeleteConfirmationTest {
    @get:Rule val compose = createRobolectricComposeRule()
    @get:Rule val temp = TemporaryFolder()

    @Test fun workspaceManagementRowNavigatesToTheExistingFileBrowser() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val destinations = mutableListOf<String>()
        compose.setContent {
            AiHarnessTheme { StorageWorkspaceNavigation { destinations += it } }
        }
        compose.onNodeWithText(app.getString(R.string.s7_storage_workspace_scope)).assertExists()
        compose.runOnIdle { assertTrue(destinations.isEmpty()) }
        compose.onNodeWithText(app.getString(R.string.s7_storage_workspace_files)).performClick()
        compose.runOnIdle { assertEquals(listOf(Destination.WORKSPACE_FILES.route), destinations) }
    }

    @Test fun cancelKeepsBothFilesAndConfirmDeletesOnlyThePreviewedFile() {
        val root = temp.newFolder("cache-fixture")
        val now = 200_000_000L
        fun scratch(name: String) = File(File(root, ReadAloudCache.DIRECTORY), name).apply {
            writeText("synthetic audio bytes")
            Files.setLastModifiedTime(toPath(), FileTime.fromMillis(now - 90_000_000L))
        }
        File(root, ReadAloudCache.DIRECTORY).mkdir()
        val picked = scratch("chat-tts-1.mp3")
        val other = scratch("meeting-tts-2.wav")
        val cache = ReadAloudCache(root)
        val snapshot = cache.preview(now)
        org.junit.Assume.assumeTrue("Filesystem must expose stable file identities", snapshot.entries.size == 2)
        val plan = cache.select(snapshot, snapshot.entries.single { it.name == picked.name })
        compose.setContent {
            var showing by remember { mutableStateOf(false) }
            AiHarnessTheme {
                TextButton(onClick = { showing = true }, modifier = Modifier.testTag("quick-delete")) { Text("Open preview") }
                if (showing) StorageDeleteDialog(plan, onDismiss = { showing = false }, onConfirm = {
                    cache.clear(plan)
                    showing = false
                })
            }
        }
        compose.onNodeWithTag("quick-delete").performClick()
        compose.onNodeWithText(picked.name).assertExists()
        compose.runOnIdle { assertTrue(picked.exists() && other.exists()) }
        compose.onNodeWithTag("storage-cancel").performClick()
        compose.runOnIdle { assertTrue(picked.exists() && other.exists()) }
        compose.onNodeWithTag("quick-delete").performClick()
        compose.onNodeWithTag("storage-confirm").performClick()
        compose.runOnIdle { assertFalse(picked.exists()); assertTrue(other.exists()) }
    }
}
