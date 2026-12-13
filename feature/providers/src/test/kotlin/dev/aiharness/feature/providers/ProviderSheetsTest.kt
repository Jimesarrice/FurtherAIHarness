package dev.aiharness.feature.providers

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.repo.ProviderRepository as Providers
import dev.aiharness.core.engine.ThinkingForm
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.engine.cloud.DiscoveredModel
import dev.aiharness.engine.cloud.DiscoveryResult
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w320dp-h480dp")
class ProviderSheetsTest {
    @get:Rule val compose = createComposeRule()

    private fun text(id: Int) = ApplicationProvider.getApplicationContext<Application>().getString(id)

    @Test
    fun filterOnlyChangesVisibilityAndRefreshUsesCurrentSelectionState() {
        var draft by mutableStateOf(DiscoveryUiState(discovering = true))
        var submitted: Set<String>? = null
        val iris = DiscoveredModel("fixture-iris", displayName = "Vision model")
        val cedar = DiscoveredModel("fixture-cedar")
        val nova = DiscoveredModel("fixture-nova", displayName = "Vision Plus")
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    AddModelsDialog(
                        state = draft,
                        onDismiss = {}, onDiscover = {}, onManualInput = {},
                        onToggle = { id -> draft = draft.copy(selected = draft.selected xor id) },
                        onSelectAll = { selected ->
                            val ids = draft.result?.models.orEmpty().map { it.id }.toSet()
                            draft = draft.copy(selected = if (selected) ids else emptySet())
                        },
                        onAdd = { submitted = draft.selected },
                    )
                }
            }
        }
        compose.onNodeWithText(text(R.string.providers_discover)).assertIsNotEnabled()
        // Discovery can run while the form still accepts manual input and Add.
        compose.onNode(hasSetTextAction() and hasText(text(R.string.providers_manual_model))).assertIsEnabled()
        val add = compose.onNodeWithTag(text(R.string.models_add)).assertIsEnabled()
        compose.runOnIdle {
            draft = draft.copy(discovering = false, result = DiscoveryResult(models = listOf(iris, cedar)),
                selected = setOf(iris.id, cedar.id))
        }
        val filter = compose.onNode(hasSetTextAction() and hasText(text(R.string.models_filter)))
        filter.performScrollTo().performTextReplacement(" VISION ")
        compose.onNodeWithText(iris.id).assertIsOn()
        compose.onNodeWithText(cedar.id).assertDoesNotExist()
        compose.runOnIdle {
            draft = draft.copy(result = DiscoveryResult(models = listOf(iris, cedar, nova)), selected = setOf(cedar.id, nova.id))
        }
        compose.onNodeWithText(iris.id).assertIsOff().performScrollTo().performClick().assertIsOn()
        compose.onNodeWithText(nova.id).assertIsOn()
        compose.onNodeWithText(cedar.id).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.providers_select_none)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(emptySet<String>(), draft.selected) }
        compose.onNodeWithText(text(R.string.providers_select_all)).performScrollTo().performClick()
        add.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(setOf(iris.id, nova.id, cedar.id), submitted) }
    }

    @Test
    fun presetPickerHidesGeminiAndKeepsCustomEntry() {
        compose.setContent {
            AiHarnessTheme {
                ProviderPresetDialog(onSelect = {}, onDismiss = {})
            }
        }
        compose.onNodeWithText("Google Gemini").assertDoesNotExist()
        compose.onNodeWithText("DeepSeek").assertExists()
        compose.onNodeWithText(text(R.string.providers_custom)).assertExists()
    }

    @Test
    fun customProviderSheetCanSelectAndDeselectAllAfterRefresh() {
        val models = listOf(DiscoveredModel("fixture-a"), DiscoveredModel("fixture-b"))
        var draft by mutableStateOf(ProviderEditorState(discovering = true))
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    ProviderEditorDialog(
                        state = draft,
                        onDismiss = {}, onChoosePreset = {}, onAdvanced = {}, onName = {},
                        onType = {}, onBaseUrl = {}, onApiKey = {}, onDiscover = {}, onToggleModel = {},
                        onSetAllModelsSelected = { selected ->
                            draft = draft.copy(selected = if (selected) models.map { it.id }.toSet() else emptySet())
                        },
                        onManualInput = {}, onSave = {},
                    )
                }
            }
        }
        val selectAll = compose.onNodeWithText(text(R.string.providers_select_all))
        val selectNone = compose.onNodeWithText(text(R.string.providers_select_none))
        selectAll.assertDoesNotExist()
        selectNone.assertDoesNotExist()
        compose.runOnIdle { draft = draft.copy(discovering = false, discovery = DiscoveryResult()) }
        selectAll.assertDoesNotExist()
        selectNone.assertDoesNotExist()
        compose.runOnIdle {
            draft = draft.copy(discovery = DiscoveryResult(models = models), selected = models.map { it.id }.toSet())
        }
        selectNone.performScrollTo().performClick()
        models.forEach { compose.onNodeWithText(it.id).assertIsOff() }
        selectAll.performScrollTo().performClick()
        models.forEach { compose.onNodeWithText(it.id).assertIsOn() }
        compose.runOnIdle { draft = draft.copy(discovering = true) }
        selectAll.assertIsNotEnabled()
        selectNone.assertIsNotEnabled()
        compose.runOnIdle { draft = draft.copy(discovering = false, presetId = "deepseek") }
        selectAll.assertDoesNotExist()
        selectNone.assertDoesNotExist()
    }

    @Test
    fun providerSheetCanDismissDiscoveryButNotSaveAndDoesNotSubmitOnDismiss() {
        var draft by mutableStateOf(ProviderEditorState(id = "provider", existingKey = true, saving = true))
        var dismissed = 0
        var saves = 0
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    ProviderEditorDialog(
                        state = draft,
                        onDismiss = { dismissed++ }, onChoosePreset = {}, onAdvanced = {}, onName = {},
                        onType = {}, onBaseUrl = {}, onApiKey = {}, onDiscover = {}, onToggleModel = {},
                        onSetAllModelsSelected = {}, onManualInput = {}, onSave = { saves++ },
                    )
                }
            }
        }
        val key = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        key.assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.providers_api_key_keep)).assertExists()
        val cancel = compose.onNodeWithText(text(CoreR.string.common_cancel)).assertIsNotEnabled()
        compose.onNodeWithTag(text(CoreR.string.common_save)).assertIsNotEnabled()
        val sheet = compose.onNodeWithTag("app-sheet")
        sheet.performSemanticsAction(SemanticsActions.Dismiss) { it() }
        compose.runOnIdle {
            assertEquals(0, dismissed)
            draft = draft.copy(saving = false, discovering = true)
        }
        key.assertIsEnabled()
        compose.onNodeWithTag(text(CoreR.string.common_save)).assertIsNotEnabled()
        sheet.performSemanticsAction(SemanticsActions.Dismiss) { it() }
        cancel.performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(2, dismissed)
            assertEquals(0, saves)
        }
    }

    @Test
    fun providerSheetShowsOnlyFieldsForSelectedProtocolAndMarksRangeErrors() {
        var draft by mutableStateOf(ProviderEditorState(
            id = "provider",
            apiType = Providers.API_OPENAI_RESPONSES,
            generation = mapOf(GenerationField.MAX_OUTPUT_TOKENS to "2"),
        ))
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    ProviderEditorDialog(
                        state = draft,
                        onDismiss = {}, onChoosePreset = {}, onAdvanced = {}, onName = {},
                        onType = {}, onBaseUrl = {}, onApiKey = {}, onDiscover = {}, onToggleModel = {},
                        onSetAllModelsSelected = {}, onManualInput = {}, onSave = {},
                        onToggleGeneration = { draft = draft.copy(generationExpanded = !draft.generationExpanded) },
                    )
                }
            }
        }
        val topK = compose.onNode(hasSetTextAction() and hasText(text(R.string.provider_native_top_k)))
        val seed = compose.onNode(hasSetTextAction() and hasText(text(R.string.provider_native_seed)))
        val penalty = compose.onNode(hasSetTextAction() and hasText(text(R.string.provider_native_presence_penalty)))
        val temperature = compose.onNode(hasSetTextAction() and hasText(text(R.string.provider_native_temperature)))
        temperature.assertDoesNotExist()
        compose.onNodeWithText(text(R.string.provider_native_generation)).performScrollTo().performClick()
        temperature.assertExists()
        topK.assertDoesNotExist()
        seed.assertDoesNotExist()
        penalty.assertDoesNotExist()
        val app = ApplicationProvider.getApplicationContext<Application>()
        compose.onNodeWithText(app.getString(R.string.provider_native_range, "16", Int.MAX_VALUE.toString())).assertExists()
        compose.runOnIdle { draft = draft.copy(apiType = Providers.API_OPENAI_CHAT_COMPLETIONS) }
        topK.assertDoesNotExist()
        seed.assertExists()
        penalty.assertExists()
        compose.runOnIdle { draft = draft.copy(apiType = Providers.API_GEMINI) }
        topK.assertExists()
        seed.assertExists()
        compose.runOnIdle { draft = draft.copy(apiType = Providers.API_ANTHROPIC) }
        topK.assertExists()
        seed.assertDoesNotExist()
        compose.onNodeWithText(text(R.string.provider_native_sampling_anthropic)).assertExists()
    }

    @Test
    fun capabilitySwitchAndContextEditsOnlySubmitFromSave() {
        var draft by mutableStateOf(CapabilityEditorState(
            modelId = "fixture-id", modelRef = "fixture-ref", displayName = "Fixture", contextWindow = "8192",
            maxOutput = "", vision = false, audioIn = false, fileIn = false, tools = true, form = ThinkingForm.NONE,
            levels = emptySet(), defaultLevel = ThinkingLevel.DEFAULT,
        ))
        var saved: CapabilityEditorState? = null
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    CapabilityDialog(
                        state = draft, onDismiss = {}, onContext = { draft = draft.copy(contextWindow = it) },
                        onMaxOutput = {}, onVision = { draft = draft.copy(vision = it) }, onAudio = {},
                        onFile = {}, onTools = {}, onForm = {}, onToggleLevel = {}, onDefaultLevel = {},
                        onSave = { saved = draft },
                    )
                }
            }
        }
        val context = compose.onNode(hasSetTextAction() and hasText(text(R.string.models_context_window)))
        context.performScrollTo().performTextReplacement("32768")
        compose.onNodeWithText(text(R.string.models_vision)).performScrollTo().assertIsOff().performClick().assertIsOn()
        compose.runOnIdle { assertEquals(null, saved) }
        compose.onNodeWithTag(text(CoreR.string.common_save)).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("32768", saved?.contextWindow)
            assertEquals(true, saved?.vision)
        }
    }
}

private infix fun Set<String>.xor(value: String): Set<String> = if (value in this) this - value else this + value
