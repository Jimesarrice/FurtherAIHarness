package dev.aiharness.feature.workspace

import androidx.lifecycle.SavedStateHandle
import dev.aiharness.core.workspace.InMemoryWorkspaceStore
import dev.aiharness.core.workspace.WorkspaceDoc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DocumentViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var store: InMemoryWorkspaceStore
    private var aiResponse: String = "AI_CONTENT"
    private var aiError: Exception? = null
    private val aiRunner = DocumentAiRunner {
        aiError?.let { throw it }
        aiResponse
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = InMemoryWorkspaceStore(
            initialDocs = listOf(WorkspaceDoc("d1", "方案", "旧内容", 1, version = 1))
        )
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm(id: String = "d1") = DocumentViewModel(
        SavedStateHandle(mapOf("documentId" to id)),
        store,
        aiRunner,
    )

    @Test
    fun `load populates content and version`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        assertEquals("旧内容", vm.state.value.content)
        assertEquals(1, vm.state.value.savedVersion)
        assertNotNull(vm.state.value.doc)
    }

    @Test
    fun `save updates content and version`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.updateContent("新内容")
        vm.save()
        advanceUntilIdle()

        assertEquals("新内容", vm.state.value.content)
        assertEquals(2, vm.state.value.savedVersion)
        assertEquals("新内容", store.readDoc("d1")?.content)
    }

    @Test
    fun `blank content is rejected`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.updateContent("   ")
        vm.save()
        advanceUntilIdle()
        assertEquals(DocumentError.CONTENT_EMPTY, vm.state.value.error)
        assertEquals("旧内容", store.readDoc("d1")?.content)
    }

    @Test
    fun `missing document reports load error`() = runTest(dispatcher) {
        val vm = vm("missing")
        advanceUntilIdle()
        assertEquals(DocumentError.LOAD_FAILED, vm.state.value.error)
        assertNull(vm.state.value.doc)
    }

    @Test
    fun `continue writing appends ai output`() = runTest(dispatcher) {
        aiResponse = "续写内容"
        val vm = vm()
        advanceUntilIdle()
        vm.continueWriting()
        advanceUntilIdle()
        assertTrue(vm.state.value.content.endsWith("续写内容"))
        assertFalse(vm.state.value.aiRunning)
    }

    @Test
    fun `polish requires apply before replacing content`() = runTest(dispatcher) {
        aiResponse = "润色后的全文"
        val vm = vm()
        advanceUntilIdle()
        vm.polish()
        advanceUntilIdle()
        assertEquals("润色后的全文", vm.state.value.pendingPolished)
        assertEquals("旧内容", vm.state.value.content)

        vm.applyPolished()
        assertEquals("润色后的全文", vm.state.value.content)
        assertNull(vm.state.value.pendingPolished)
    }

    @Test
    fun `discard polished keeps original content`() = runTest(dispatcher) {
        aiResponse = "润色后的全文"
        val vm = vm()
        advanceUntilIdle()
        vm.polish()
        advanceUntilIdle()
        vm.discardPolished()
        assertNull(vm.state.value.pendingPolished)
        assertEquals("旧内容", vm.state.value.content)
    }

    @Test
    fun `ai failure surfaces error`() = runTest(dispatcher) {
        aiError = IllegalStateException("no model")
        val vm = vm()
        advanceUntilIdle()
        vm.continueWriting()
        advanceUntilIdle()
        assertEquals(DocumentError.AI_FAILED, vm.state.value.error)
        assertFalse(vm.state.value.aiRunning)
    }
    @Test
    fun `polish includes entire long document and preserves tail`() = runTest(dispatcher) {
        val original = "x".repeat(7000) + "TAIL_MARKER"
        var prompt = ""
        val runner = DocumentAiRunner { prompt = it; original + " polished" }
        val vm = DocumentViewModel(SavedStateHandle(mapOf("documentId" to "d1")), store, runner)
        advanceUntilIdle()
        vm.updateContent(original)
        vm.polish()
        advanceUntilIdle()
        assertTrue(prompt.contains("TAIL_MARKER"))
        vm.applyPolished()
        assertTrue(vm.state.value.content.contains("TAIL_MARKER"))
    }

    @Test
    fun `applying old polish cannot overwrite newly typed content`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.polish()
        advanceUntilIdle()
        vm.updateContent("new manual edit")
        vm.applyPolished()
        assertEquals("new manual edit", vm.state.value.content)
        assertEquals(DocumentError.AI_FAILED, vm.state.value.error)
    }

    @Test
    fun `double save creates only one version and keeps typing during save`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.updateContent("save snapshot")
        vm.save()
        vm.save()
        vm.updateContent("typed during save")
        advanceUntilIdle()
        assertEquals(2, vm.state.value.savedVersion)
        assertEquals("save snapshot", store.readDoc("d1")?.content)
        assertEquals("typed during save", vm.state.value.content)
    }

}
