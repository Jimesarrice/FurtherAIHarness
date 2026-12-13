package dev.aiharness.feature.workspace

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
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var store: InMemoryWorkspaceStore

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = InMemoryWorkspaceStore(
            initialDocs = listOf(WorkspaceDoc("d1", "旧文档", "内容", 1))
        )
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `refresh lists documents`() = runTest(dispatcher) {
        val vm = WorkspaceViewModel(store)
        advanceUntilIdle()
        assertEquals(listOf("旧文档"), vm.state.value.docs.map { it.title })
    }

    @Test
    fun `create adds document and calls back`() = runTest(dispatcher) {
        val vm = WorkspaceViewModel(store)
        advanceUntilIdle()
        var created: String? = null
        vm.startCreate()
        vm.updateNewTitle("新文档")
        vm.create { created = it }
        advanceUntilIdle()

        assertEquals("新文档", store.readDoc(created!!)?.title)
        assertEquals(2, store.listDocs().size)
        assertTrue(vm.state.value.creating.not())
    }

    @Test
    fun `blank title is rejected`() = runTest(dispatcher) {
        val vm = WorkspaceViewModel(store)
        advanceUntilIdle()
        vm.startCreate()
        vm.create { error("不应创建") }
        advanceUntilIdle()
        assertEquals(WorkspaceError.TITLE_REQUIRED, vm.state.value.error)
        assertEquals(1, store.listDocs().size)
    }

    @Test
    fun `delete removes document`() = runTest(dispatcher) {
        val vm = WorkspaceViewModel(store)
        advanceUntilIdle()
        vm.delete(vm.state.value.docs.single())
        advanceUntilIdle()
        assertTrue(store.listDocs().isEmpty())
    }
}
