package dev.aiharness.feature.workspace

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.workspace.InMemoryWorkspaceStore
import dev.aiharness.core.workspace.WorkspaceDoc
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkspaceHomeTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val temp = TemporaryFolder()

    private val tabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    private fun text(id: Int, vararg args: Any): String =
        ApplicationProvider.getApplicationContext<Application>().getString(id, *args)
    private fun tab(label: Int) = compose.onNode(tabRole and hasText(text(label)))

    @Test
    fun allFiveSectionsAreOrderedReadableAndReachableAtLargeFont() {
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                    WorkspaceHome(
                        documents = { Text("Documents fixture") },
                        meetings = { Text("Meetings fixture") },
                        library = { Text("Library fixture") },
                        projects = { Text("Projects fixture") },
                        videos = { Text("Videos fixture") },
                    )
                }
            }
        }
        compose.onNodeWithTag("workspace-segments")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))
        tab(R.string.tab_documents).assertIsSelected()
        compose.onNodeWithText("Documents fixture").assertIsDisplayed()
        val destinations = listOf(
            R.string.tab_documents to "Documents fixture",
            R.string.tab_meetings to "Meetings fixture",
            R.string.tab_library to "Library fixture",
            R.string.tab_projects to "Projects fixture",
            R.string.tab_videos to "Videos fixture",
        )
        assertEquals(destinations.map { text(it.first) }, compose.onAllNodes(tabRole).fetchSemanticsNodes()
            .map { it.config[SemanticsProperties.Text].single().text })
        destinations.forEach { (label, content) ->
            val option = tab(label).performScrollTo().assertIsDisplayed().assertHasClickAction()
            option.performClick().assertIsSelected()
            val bounds = option.getUnclippedBoundsInRoot()
            assertTrue(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp)
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text(label), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertEquals(2f, layout.layoutInput.density.fontScale)
            assertEquals(1, layout.lineCount)
            assertFalse(layout.didOverflowHeight)
            // Centered line coordinates are relative to the paragraph's layout constraint.
            val lineWidth = layout.getLineRight(0) - layout.getLineLeft(0)
            assertTrue(lineWidth <= layout.layoutInput.constraints.maxWidth, "${text(label)}: $lineWidth")
            compose.onNodeWithText(content).assertIsDisplayed()
        }
    }

    @Test
    fun documentsOpenByDefaultEvenWithFilesAvailable() {
        compose.setContent {
            AiHarnessTheme {
                WorkspaceHome(
                    documents = { Text("Docs fixture") },
                    meetings = {},
                    library = {},
                    projects = {},
                    videos = {},
                    files = { Text("Files fixture") },
                )
            }
        }
        val labels = listOf(R.string.tab_documents, R.string.tab_meetings, R.string.tab_library,
            R.string.tab_projects, R.string.tab_videos, R.string.tab_files)
        assertEquals(labels.map { text(it) }, compose.onAllNodes(tabRole).fetchSemanticsNodes()
            .map { it.config[SemanticsProperties.Text].single().text })
        tab(R.string.tab_documents).assertIsSelected().assertIsDisplayed()
        compose.onNodeWithText("Docs fixture").assertIsDisplayed()
        tab(R.string.tab_files).performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("Files fixture").assertIsDisplayed()
        tab(R.string.tab_documents).performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("Docs fixture").assertIsDisplayed()
    }

    @Test
    fun existingFileBrowserShowsTheOriginalFileAndCancelLeavesItInPlace() {
        val root = temp.newFolder("agent-files")
        val file = File(root, "synthetic-export.txt").apply { writeText("fixture only") }
        compose.setContent {
            AiHarnessTheme { FilesTab(root = root, fileProviderAuthority = "fixture.files") }
        }

        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(file.name), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(file.name, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.files_item_actions, file.name)).performClick()
        compose.onNodeWithText(text(R.string.workspace_delete)).performClick()
        compose.onNodeWithText(text(R.string.files_delete_file, file.name)).assertIsDisplayed()
        compose.onNodeWithText(text(CoreR.string.common_cancel)).performClick()
        compose.onNodeWithText(text(R.string.files_delete_file, file.name)).assertDoesNotExist()
        assertEquals("fixture only", file.readText())
    }

    @Test
    fun optionalSlotsKeepIdentityAcrossReorderingAndStateRestoration() {
        var projects by mutableStateOf(false)
        var videos by mutableStateOf(true)
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(
                    LocalReducedMotion provides true,
                    LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
                ) {
                    WorkspaceHome(
                        documents = { Text("Docs fixture") },
                        meetings = { Text("Meetings fixture") },
                        library = { Text("Library fixture") },
                        projects = if (projects) ({ Text("Projects fixture") }) else null,
                        videos = if (videos) ({ Text("Videos fixture") }) else null,
                    )
                }
            }
        }
        compose.onAllNodes(tabRole).assertCountEquals(4)
        tab(R.string.tab_projects).assertDoesNotExist()
        tab(R.string.tab_videos).performScrollTo().performClick().assertIsSelected()
        compose.runOnIdle { projects = true }
        tab(R.string.tab_videos).assertIsSelected().assertIsDisplayed()
        compose.onNodeWithText("Videos fixture").assertIsDisplayed()

        // Scroll away manually, then recreate: the restored selection must be brought back into view.
        val video = tab(R.string.tab_videos)
        val shownVideo = video.fetchSemanticsNode().boundsInRoot
        tab(R.string.tab_documents).performScrollTo()
        video.assertIsNotDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        video.assertIsSelected().assertIsDisplayed()
        assertEquals(shownVideo.width, video.fetchSemanticsNode().boundsInRoot.width)
        compose.onNodeWithText("Videos fixture").assertIsDisplayed()

        compose.runOnIdle { videos = false }
        tab(R.string.tab_videos).assertDoesNotExist()
        tab(R.string.tab_documents).assertIsSelected().assertIsDisplayed()
        compose.onNodeWithText("Docs fixture").assertIsDisplayed()
        tab(R.string.tab_projects).performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("Projects fixture").assertIsDisplayed()
        compose.runOnIdle { projects = false }
        compose.onAllNodes(tabRole).assertCountEquals(3)
        tab(R.string.tab_documents).assertIsSelected().assertIsDisplayed()
    }

    @Test
    fun documentCardOpensAndCancelDeleteDoesNotOpenOrRemoveIt() {
        val doc = WorkspaceDoc("meeting-fixture", "Synthetic transcript", "Fixture content", 1L)
        val store = InMemoryWorkspaceStore(initialDocs = listOf(doc))
        val viewModel = WorkspaceViewModel(store)
        val opened = mutableListOf<String>()
        compose.setContent {
            AiHarnessTheme { DocumentsTab({ opened += it }, viewModel = viewModel) }
        }
        val card = compose.onNodeWithText(doc.title)
        card.assertIsDisplayed().performClick()
        val delete = compose.onNodeWithContentDescription(text(R.string.workspace_delete_item, doc.title))
        delete.assertIsDisplayed().performClick()
        val dialogTitle = compose.onNodeWithText(text(R.string.workspace_delete_title))
        dialogTitle.assertIsDisplayed()
        compose.onNodeWithText(text(R.string.workspace_delete_meeting_copy_notice), substring = true)
            .assertIsDisplayed()
        compose.onNodeWithText(text(CoreR.string.common_cancel)).performClick()
        dialogTitle.assertDoesNotExist()
        card.assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(doc.id), opened)
            assertEquals(listOf(doc), viewModel.state.value.docs)
        }
    }
}
