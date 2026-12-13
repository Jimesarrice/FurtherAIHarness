package dev.aiharness.ui.settings

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.device.UnifiedTrash
import dev.aiharness.ui.createRobolectricComposeRule
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w700dp-h1200dp-mdpi")
class UnifiedTrashConfirmationTest {
    @get:Rule val compose = createRobolectricComposeRule()
    @get:Rule val temp = TemporaryFolder()

    @Test fun allSectionsRenderAndOneReadFailureDoesNotHideOtherRows() {
        val file = UnifiedTrash.Entry.Backup(FileOperations.TrashEntry("file-fixture", "trash", "note.txt", 1, 3))
        val rows = mapOf(
            UnifiedTrash.Section.FILES to TrashRows.Loaded(listOf(file)),
            UnifiedTrash.Section.PROJECTS to TrashRows.Failed("synthetic read failure"),
            UnifiedTrash.Section.VIDEOS to TrashRows.Loaded(emptyList()),
            UnifiedTrash.Section.TODOS to TrashRows.Loading,
        )
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        compose.setContent {
            var query by remember { mutableStateOf("") }
            AiHarnessTheme {
                UnifiedTrashContent(rows, query, { query = it }, false, {}, null, null,
                    { _, _ -> error("unexpected purge") }, { error("unexpected restore") })
            }
        }
        val resources = dev.aiharness.core.ui.R.string.s7_trash_files
        compose.onNodeWithText(app.getString(resources)).assertExists()
        compose.onNodeWithTag("trash-restore-file-fixture").assertExists()
        compose.onNodeWithText("synthetic read failure", substring = true).assertExists()
        assertTrue(compose.onAllNodesWithText(app.getString(dev.aiharness.core.ui.R.string.s7_trash_videos)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText(app.getString(dev.aiharness.core.ui.R.string.s7_trash_todos)).fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithTag("trash-search").performTextInput("no match fixture")
        compose.onNodeWithTag("trash-restore-file-fixture").assertDoesNotExist()
        compose.onNodeWithText(app.getString(dev.aiharness.core.ui.R.string.s7_trash_no_matches)).assertExists()
    }

    @Test fun cancelAtEitherStepThenRequireBothStepsAgain() {
        val root = temp.newFolder("trash-fixture").canonicalFile
        val token = UUID.randomUUID().toString()
        // Seed a legacy trash entry so Robolectric can exercise the dialog and purge on the JVM.
        val backup = File(root, ".tool-state/trash/$token").apply {
            check(parentFile!!.mkdirs())
            writeText("synthetic backup")
        }
        File(root, ".tool-state/undo/$token.json").apply {
            check(parentFile!!.mkdirs())
            writeText(buildJsonObject {
                put("kind", "deleted")
                put("target", File(root, "note.txt").path)
                put("other", backup.path)
            }.toString())
        }
        val ops = FileOperations(SafeFileSystem(root))
        assertEquals(token, ops.trashEntries().single().token)
        var executions = 0
        compose.setContent {
            var preview by remember { mutableStateOf<UnifiedTrash.Preview.Files?>(null) }
            AiHarnessTheme {
                TextButton(onClick = { preview = UnifiedTrash.Preview.Files(ops.previewTrash(token)) },
                    modifier = Modifier.testTag("preview-fixture")) { Text("Preview fixture") }
                preview?.let { snapshot ->
                    TrashConfirmationDialog(snapshot, onDismiss = { preview = null }, onExecute = {
                        executions++
                        val result = ops.purgeConfirmedTrash(snapshot.value)
                        assertFalse(result.isError, result.content)
                    })
                }
            }
        }
        fun click(tag: String) { compose.onNodeWithTag(tag).performClick() }
        fun untouched() = compose.runOnIdle {
            assertEquals(0, executions)
            assertEquals(token, ops.trashEntries().single().token)
        }
        click("preview-fixture"); click("trash-cancel"); untouched()
        click("preview-fixture"); click("trash-confirm-1"); untouched()
        click("trash-cancel"); untouched()
        click("preview-fixture"); click("trash-confirm-1"); untouched()
        click("trash-confirm-2")
        compose.runOnIdle {
            assertEquals(1, executions)
            assertEquals(emptyList(), ops.trashEntries())
        }
    }
}
