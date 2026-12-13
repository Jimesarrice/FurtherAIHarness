package dev.aiharness.feature.providers

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeepSeekToolsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun missingProviderShowsLoadingOrEmptyAndErrorWithoutOperationEntrances() {
        val ui = FakeScreen(DeepSeekToolsState(searchResults = listOf(result), files = listOf(remoteFile)))
        show(ui)
        visible(R.string.deepseek_tools_loading)
        compose.onAllNodes(hasClickAction() or hasSetTextAction()).assertCountEquals(0)
        compose.runOnIdle { ui.state = ui.state.copy(loading = false, error = "fixture missing provider") }
        visible(hasText(text(R.string.deepseek_tools_error, "fixture missing provider")))
        visible(R.string.deepseek_tools_no_provider)
        compose.onNodeWithText(text(R.string.deepseek_tools_loading)).assertDoesNotExist()
        compose.onAllNodes(hasClickAction() or hasSetTextAction()).assertCountEquals(0)
        compose.runOnIdle { assertTrue(ui.calls.isEmpty()) }
    }

    @Test
    fun narrowSearchAndFetchKeepInputsAndDistinctActionsReachableAtLargeFontScale() {
        val ui = FakeScreen(ready)
        show(ui)
        visible(R.string.deepseek_tools_provider_section)
        assertWraps(provider.name)
        val balance = text(R.string.deepseek_tools_balance, "CNY 12.34")
        visible(hasText(balance))
        taggedAction("deepseek-refresh-balance").assertIsEnabled().tap()
        visible(R.string.deepseek_tools_search)
        visible(R.string.deepseek_tools_search_hint)
        input(R.string.deepseek_tools_query).performTextReplacement("synthetic query")
        val count = input(R.string.deepseek_tools_count)
        count.assert(hasText("8")).performTextReplacement("17")
        val needContent = visible(hasText(text(R.string.deepseek_tools_need_content)) and hasClickAction())
        needContent.assertIsOff().tap()
        needContent.assertIsOn()
        action(R.string.deepseek_tools_search_action).assertIsEnabled().tap()
        action(R.string.deepseek_tools_summarize).assertIsNotEnabled().tap()
        val typedUrl = "https://manual.invalid/fixture"
        input(R.string.deepseek_tools_url_hint).performTextReplacement(typedUrl)
        action(R.string.deepseek_tools_fetch_action).assertIsEnabled().tap()
        compose.runOnIdle {
            assertEquals(listOf("balance", "search:synthetic query:17:true", "fetch:$typedUrl"), ui.calls)
            ui.state = ui.state.copy(
                searching = true,
                fetching = true,
                searchResults = listOf(result),
                searchAnswer = "Synthetic search answer",
                fetchError = "fixture fetch error",
            )
        }
        action(R.string.deepseek_tools_search_action).assertIsNotEnabled().tap()
        visible(R.string.deepseek_tools_searching)
        action(R.string.deepseek_tools_summarize).assertIsEnabled()
        assertWraps(text(R.string.deepseek_tools_summarize))
        action(R.string.deepseek_tools_summarize).tap()
        visible(hasText(result.title))
        visible(hasText(text(R.string.deepseek_tools_result_meta, result.url, "0.75", -1)))
        visible(hasText(result.snippet))
        visible(hasText(result.summary))
        action(R.string.deepseek_tools_fetch_result).assertIsEnabled().tap()
        visible(hasText("Synthetic search answer"))
        action(R.string.deepseek_tools_fetch_action).assertIsNotEnabled().tap()
        visible(hasText(text(R.string.deepseek_tools_error, "fixture fetch error")))
        compose.runOnIdle {
            assertEquals(
                listOf("balance", "search:synthetic query:17:true", "fetch:$typedUrl", "summarize", "result:${result.url}"),
                ui.calls,
            )
            ui.state = ui.state.copy(
                searching = false,
                summarizing = true,
                searchError = "fixture search error",
                fetchedPage = FetchedPageUi("Synthetic fetched page", "Fetched text fixture"),
            )
        }
        action(R.string.deepseek_tools_search_action).assertIsEnabled()
        action(R.string.deepseek_tools_summarize).assertIsNotEnabled()
        visible(hasText(text(R.string.deepseek_tools_error, "fixture search error")))
        visible(hasText("Synthetic fetched page"))
        visible(hasText("Fetched text fixture"))
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h480dp-mdpi")
    fun fileActionsOnlyCallTheFakeOnTapAndFollowIndependentBusyStates() {
        val ui = FakeScreen(ready.copy(filesLoading = true))
        show(ui, ThemeMode.DARK)
        visible(R.string.deepseek_tools_file_section)
        action(R.string.deepseek_tools_analyze).assertIsNotEnabled().tap()
        action(R.string.deepseek_tools_ocr).assertIsNotEnabled().tap()
        taggedAction("deepseek-refresh-files").assertIsNotEnabled().tap()
        visible(R.string.deepseek_tools_files_empty)
        compose.runOnIdle { assertTrue(ui.calls.isEmpty()) }
        action(R.string.deepseek_tools_pick).assertIsEnabled().tap()
        compose.runOnIdle {
            assertEquals(listOf("pick"), ui.calls)
            ui.state = ui.state.copy(
                pickedFile = PickedFileUi("synthetic-report.pdf", 2048, File("unused-test-file.pdf")),
                uploading = true,
                files = listOf(remoteFile, remoteFile.copy(id = "fixture-b", filename = "other-fixture.pdf")),
                uploadedFileId = "fixture-upload",
            )
        }
        visible(hasText(text(R.string.deepseek_tools_file_info, "synthetic-report.pdf", "2 KB")))
        val richLayout = visible(hasText(text(R.string.deepseek_tools_rich)) and hasClickAction())
        richLayout.assertIsOff().tap()
        richLayout.assertIsOn()
        input(R.string.deepseek_tools_question).performTextReplacement("Synthetic question\nSecond line")
        action(R.string.deepseek_tools_analyze).assertIsNotEnabled().tap()
        visible(R.string.deepseek_tools_working)
        action(R.string.deepseek_tools_ocr).assertIsEnabled().tap()
        compose.runOnIdle {
            assertEquals(listOf("pick", "ocr:true"), ui.calls)
            ui.state = ui.state.copy(
                uploading = false,
                ocrLoading = true,
                filesLoading = false,
                analysisAnswer = "Synthetic file answer",
                analysisError = "fixture file error",
                ocrPages = listOf("OCR page fixture", ""),
            )
        }
        action(R.string.deepseek_tools_ocr).assertIsNotEnabled().tap()
        visible(R.string.deepseek_tools_extracting)
        action(R.string.deepseek_tools_analyze).assertIsEnabled().tap()
        visible(hasText(text(R.string.deepseek_tools_file_id, "fixture-upload")))
        visible(hasText(text(R.string.deepseek_tools_error, "fixture file error")))
        visible(hasText("Synthetic file answer"))
        visible(R.string.deepseek_tools_ocr_pages)
        visible(hasText("OCR page fixture"))
        visible(hasText(text(R.string.deepseek_tools_page, 2)))
        visible(hasText("—"))
        taggedAction("deepseek-refresh-files").assertIsEnabled().tap()
        assertWraps(remoteFile.filename)
        taggedAction("deepseek-delete-fixture-a").assertIsEnabled()
        compose.runOnIdle {
            assertEquals(listOf("pick", "ocr:true", "analyze:Synthetic question\nSecond line", "files"), ui.calls)
            ui.state = ui.state.copy(filesLoading = true)
        }
        taggedAction("deepseek-delete-fixture-b").assertIsEnabled().tap()
        compose.runOnIdle {
            assertEquals(
                listOf("pick", "ocr:true", "analyze:Synthetic question\nSecond line", "files", "delete:fixture-b"),
                ui.calls,
            )
        }
    }

    private fun show(ui: FakeScreen, theme: ThemeMode = ThemeMode.LIGHT) {
        compose.setContent {
            AiHarnessTheme(mode = theme) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                    DeepSeekToolsContent(state = ui.state, actions = ui.actions)
                }
            }
        }
    }

    private fun visible(id: Int) = visible(hasText(text(id)))

    private fun visible(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        val list = compose.onNode(hasScrollToIndexAction())
        // First compose the lazy section, then scroll to its specific control rather than the whole section.
        list.performScrollToNode(matcher)
        val node = compose.onNode(matcher).performScrollTo().assertIsDisplayed()
        val viewport = list.getUnclippedBoundsInRoot()
        val bounds = node.getUnclippedBoundsInRoot()
        assertTrue("$bounds outside $viewport", bounds.left >= viewport.left && bounds.right <= viewport.right)
        assertTrue("$bounds outside $viewport", bounds.top >= viewport.top && bounds.bottom <= viewport.bottom)
        return node
    }

    private fun input(id: Int) = visible(hasSetTextAction() and hasText(text(id))).assertIsEnabled()

    private fun action(id: Int) = touchTarget(hasText(text(id)) and hasClickAction())

    private fun taggedAction(tag: String) = touchTarget(hasTestTag(tag) and hasClickAction())

    private fun touchTarget(matcher: SemanticsMatcher) = visible(matcher).also { node ->
        val bounds = node.getUnclippedBoundsInRoot()
        assertTrue("Touch target: $bounds", bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp)
    }

    private fun SemanticsNodeInteraction.tap() = performTouchInput { click() }

    private fun assertWraps(value: String) {
        visible(hasText(value))
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(value, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue("Expected multiple lines: $value", layout.lineCount > 1)
        assertFalse("Text overflow: $value", layout.hasVisualOverflow)
    }

    private fun text(id: Int, vararg args: Any): String =
        ApplicationProvider.getApplicationContext<Application>().getString(id, *args)

    private class FakeScreen(initialState: DeepSeekToolsState) {
        var state by mutableStateOf(initialState)
        val calls = mutableListOf<String>()
        val actions = DeepSeekToolsActions(
            refreshBalance = { calls += "balance" },
            updateSearchQuery = { state = state.copy(searchQuery = it) },
            updateSearchCount = { state = state.copy(searchCount = it) },
            setNeedContent = { state = state.copy(needContent = it) },
            search = { calls += "search:${state.searchQuery}:${state.searchCount}:${state.needContent}" },
            summarizeSearch = { calls += "summarize" },
            updateFetchUrl = { state = state.copy(fetchUrl = it) },
            fetch = { calls += "fetch:${state.fetchUrl}" },
            fetchResult = { calls += "result:$it" },
            pickFile = { calls += "pick" },
            setRichLayout = { state = state.copy(richLayout = it) },
            updateQuestion = { state = state.copy(question = it) },
            uploadAndAnalyze = { calls += "analyze:${state.question}" },
            extractText = { calls += "ocr:${state.richLayout}" },
            refreshFiles = { calls += "files" },
            deleteFile = { calls += "delete:$it" },
        )
    }

    private val provider = ProviderEntity(
        id = "fixture-provider",
        name = "A deliberately long synthetic DeepSeek provider name",
        apiType = "openai",
        baseUrl = "https://provider.invalid",
        keyRef = null,
        createdAt = 0,
    )
    private val ready = DeepSeekToolsState(
        loading = false,
        provider = provider,
        balance = DeepSeekBalanceUi(total = "12.34", currency = "CNY", available = true),
    )
    private val result = SearchResultUi(
        title = "Synthetic search result",
        url = "https://result.invalid/fixture",
        snippet = "Synthetic snippet",
        summary = "Synthetic summary",
        content = "",
        siteName = null,
        date = null,
        score = 0.75,
        authority = null,
    )
    private val remoteFile = DsFileUi(
        id = "fixture-a",
        filename = "A deliberately long synthetic filename with many words.pdf",
        bytes = 1024,
        purpose = "fixture-purpose",
    )
}
