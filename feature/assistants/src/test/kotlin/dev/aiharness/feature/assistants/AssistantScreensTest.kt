package dev.aiharness.feature.assistants

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AssistantEntity
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.ui.theme.ThemeMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w320dp-h480dp")
class AssistantScreensTest {
    @get:Rule val compose = createComposeRule()

    private fun text(id: Int, vararg args: Any): String =
        ApplicationProvider.getApplicationContext<Application>().getString(id, *args)

    @Test
    fun longModelSheetScrollsAndSelectionOnlyUpdatesTheDraft() {
        val models = List(50) { index ->
            ModelEntity("fixture-$index", "fixture-provider", "fixture-$index", "Fixture model $index", addedAt = index.toLong())
        }
        var draft by mutableStateOf(AssistantEditorUiState(models = models))
        var saved: AssistantEditorUiState? = null
        compose.setContent {
            AiHarnessTheme(mode = ThemeMode.DARK) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    AssistantEditorForm(
                        state = draft,
                        onName = { draft = draft.copy(name = it) },
                        onPrompt = { draft = draft.copy(systemPrompt = it) },
                        onModel = { draft = draft.copy(defaultModelRef = it) },
                        onThinkingLevel = { draft = draft.copy(thinkingLevel = it) },
                        onContextLimit = { draft = draft.copy(contextLimit = it) },
                        onToggleTool = { tool ->
                            draft = draft.copy(toolSet = if (tool in draft.toolSet) draft.toolSet - tool else draft.toolSet + tool)
                        },
                        onSave = { saved = draft },
                    )
                }
            }
        }
        val form = compose.onNodeWithTag("assistant-editor-form")
        form.performScrollToIndex(1)
        compose.onNodeWithTag("assistant-name").performScrollTo().performTextReplacement("Fixture draft")
        compose.onNodeWithTag("assistant-prompt").performScrollTo().performTextReplacement("Fixture prompt {{date}}")
        val save = compose.onNodeWithTag("assistant-save")
        save.assertIsDisplayed()
        form.performScrollToIndex(2)
        val picker = compose.onNodeWithTag("assistant-model-picker")
        picker.assertIsDisplayed().performClick()
        val sheet = compose.onNodeWithTag("app-sheet")
        val options = compose.onNodeWithTag("assistant-model-options")
        val radioRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        val none = compose.onNode(radioRole and hasText(text(R.string.assistant_none)))
        sheet.assertIsDisplayed()
        options.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))
        none.assert(radioRole).assertIsSelected().assertHasClickAction()
        options.performScrollToIndex(models.size)
        val last = compose.onNode(radioRole and hasText(models.last().displayName))
        last.assertIsDisplayed().assertIsNotSelected().performClick()
        sheet.assertDoesNotExist()
        picker.assert(hasText(models.last().displayName))
        compose.runOnIdle {
            assertNull(saved)
            assertEquals(models.last().id, draft.defaultModelRef)
            assertEquals("Fixture draft", draft.name)
            assertEquals("Fixture prompt {{date}}", draft.systemPrompt)
        }

        picker.performClick()
        options.performScrollToIndex(models.size)
        last.assertIsSelected()
        compose.onNodeWithText(text(CoreR.string.common_cancel)).assertIsDisplayed().performClick()
        sheet.assertDoesNotExist()
        compose.runOnIdle { assertEquals(models.last().id, draft.defaultModelRef) }

        picker.performClick()
        none.assertIsNotSelected()
        sheet.performSemanticsAction(SemanticsActions.Dismiss) { it() }
        compose.runOnIdle { assertEquals(models.last().id, draft.defaultModelRef) }

        picker.performClick()
        none.performClick()
        compose.runOnIdle { assertNull(draft.defaultModelRef) }
        form.performScrollToIndex(3)
        compose.onNodeWithText("calculate").performScrollTo().assertIsOff().performClick().assertIsOn()
        save.assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(draft, saved)
            assertEquals(setOf("calculate"), assertNotNull(saved).toolSet)
        }
    }

    @Test
    fun missingModelsDoNotClearUnlistedReferenceAndSavingDisablesSaveAction() {
        val draft = AssistantEditorUiState(
            defaultModelRef = "unlisted-fixture",
            saving = true,
            error = AssistantError.SAVE_FAILED,
        )
        var modelChanges = 0
        compose.setContent {
            AiHarnessTheme(mode = ThemeMode.LIGHT) {
                CompositionLocalProvider(LocalReducedMotion provides false) {
                    AssistantEditorForm(draft, {}, {}, { modelChanges++ }, {}, {}, {}, {})
                }
            }
        }
        compose.onNodeWithTag("assistant-save").assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.assistants_error_save)).assertIsDisplayed()
        compose.onNodeWithTag("assistant-editor-form").performScrollToIndex(2)
        val picker = compose.onNodeWithTag("assistant-model-picker")
        picker.assert(hasText(text(R.string.assistant_model_unavailable))).performClick()
        compose.onNodeWithText(text(R.string.assistant_none)).assertIsDisplayed().assertIsNotSelected()
        compose.onNodeWithText(text(CoreR.string.common_cancel)).performClick()
        compose.runOnIdle { assertEquals(0, modelChanges) }
    }

    @Test
    fun defaultAssistantFirstWithIndependentOpenDeleteAndTransferActions() {
        val general = AssistantEntity("preset-general", "General fixture", "Prompt", null, presetId = "preset-general")
        val custom = AssistantEntity("fixture", "Custom fixture", "Prompt", null, presetId = null)
        val assistants = listOf(general, custom)
        var preferred by mutableStateOf<String?>(custom.id)
        val opens = mutableListOf<String>()
        val deletes = mutableListOf<String>()
        var imports = 0
        var exports = 0
        compose.setContent {
            AiHarnessTheme(mode = ThemeMode.LIGHT) {
                AssistantsList(AssistantsUiState(assistants), preferred, { opens += it }, { imports++ }, { exports++ }, { deletes += it })
            }
        }
        val defaultHeader = compose.onNodeWithText(text(CoreR.string.settings_default_assistant))
        val othersHeader = compose.onNodeWithText(text(R.string.assistants_other_section))
        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        defaultHeader.assert(heading)
        othersHeader.assert(heading)
        val customNode = compose.onNodeWithText(custom.name)
        assertTrue(customNode.fetchSemanticsNode().boundsInRoot.top < othersHeader.fetchSemanticsNode().boundsInRoot.top)
        customNode.performClick()
        compose.onNodeWithText(text(R.string.assistants_new)).performClick()
        compose.onNodeWithText(text(R.string.assistants_import)).performClick()
        compose.onNodeWithText(text(R.string.assistants_export)).performClick()
        val deleteGeneral = compose.onNodeWithContentDescription(text(R.string.assistants_delete_label, general.name))
        deleteGeneral.performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.assistants_delete_message, general.name)).assertIsDisplayed()
        compose.onNodeWithTag("app-dialog-dismiss").performClick()
        compose.runOnIdle {
            assertEquals(listOf(custom.id, "new"), opens)
            assertEquals(1, imports)
            assertEquals(1, exports)
            assertTrue(deletes.isEmpty())
            preferred = null
        }
        assertTrue(compose.onNodeWithText(general.name).fetchSemanticsNode().boundsInRoot.top <
            othersHeader.fetchSemanticsNode().boundsInRoot.top)
        deleteGeneral.performScrollTo().performClick()
        compose.onNodeWithTag("app-dialog-confirm").performClick()
        compose.runOnIdle { assertEquals(listOf(general.id), deletes) }
    }
}
