package dev.aiharness.feature.chat

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeModelGroupingTest {
    @get:Rule val compose = createComposeRule()

    private val a = ProviderEntity("a", "Same · Name", "openai", "https://a.invalid", null, createdAt = 0)
    private val b = a.copy(id = "b", baseUrl = "https://b.invalid")
    private fun model(provider: ProviderEntity, index: Int) = ModelEntity(
        id = "${provider.id}-$index", providerId = provider.id, modelId = "api-$index",
        displayName = "Model · $index", addedAt = index.toLong(),
    )

    @Test fun `same-name providers have separate headers and the last option can be selected on a short screen`() {
        val models = chatModelOptions(listOf(model(a, 1)) + (2..45).map { model(b, it) }, listOf(a, b),
            listOf(LocalChatModel("ready.gguf", "Ready · Local")))
        val selection = mutableStateOf("local:ready.gguf")
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides false) {
                    ChatHomeScreen({ _, _ -> }, creating = false, models = models, selectedModelId = selection.value,
                        onSelectModel = { selection.value = it }, homeTouchGlowEnabled = false)
                }
            }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val title = compose.onNodeWithText(app.getString(R.string.chat_select_model))
        val list = compose.onNodeWithTag("chat-model-list")
        compose.onNodeWithTag("home-model-button").performClick()
        title.assertIsDisplayed()
        compose.onNodeWithTag("chat-model-group-local").assertIsDisplayed()
        compose.onNodeWithTag("chat-model:local:ready.gguf").assertIsDisplayed().assertIsSelected()
        list.performScrollToKey("provider:a")
        compose.onNodeWithTag("chat-model-provider:a").assertIsDisplayed()
        list.performScrollToKey("provider:b")
        compose.onNodeWithTag("chat-model-provider:b").assertIsDisplayed()
        list.performScrollToKey("model:b-45")
        title.assertIsDisplayed()
        compose.onNodeWithText("Model · 45").assertIsDisplayed()
        compose.onNodeWithTag("chat-model:b-45").assertIsNotSelected().performClick()
        compose.runOnIdle { assertEquals("b-45", selection.value) }
    }

    @Test fun `short reduced-motion sheet wraps content and retains selection semantics`() {
        val models = chatModelOptions(emptyList(), emptyList(), listOf(LocalChatModel("ready.gguf", "Ready")))
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    ModelSelectionSheet(models, "local:ready.gguf", {}, {}, null)
                }
            }
        }
        val sheet = compose.onNodeWithTag("app-sheet").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(sheet.bottom - sheet.top < 250.dp, "Short list should not fill the viewport: $sheet")
        compose.onNodeWithTag("chat-model:local:ready.gguf").assertIsDisplayed().assertIsSelected()
    }
}
