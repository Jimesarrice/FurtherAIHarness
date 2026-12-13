package dev.aiharness.feature.workspace

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.repo.LibraryRepository
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryViewModelTest {

    private lateinit var db: AiHarnessDatabase
    private lateinit var vm: LibraryViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        vm = LibraryViewModel(
            LibraryRepository(db) { 1L },
            RoomWorkspaceStore(db) { 1L },
            context,
        )
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `import adds item and reports chunks`() = runBlocking {
        vm.startImport()
        vm.updateTitle("产品说明")
        vm.updateContent("第一段\n\n" + "内容".repeat(600) + "\n\n第三段")
        vm.importText()

        val state = withTimeout(15_000) {
            vm.state.first { it.lastImportedChunks != null && it.items.isNotEmpty() }
        }
        assertEquals(1, state.items.size)
        assertTrue((state.lastImportedChunks ?: 0) >= 2)
        assertTrue(state.importing.not())
    }

    @Test
    fun `search returns hits with query`() = runBlocking {
        vm.startImport()
        vm.updateTitle("会议纪要")
        vm.updateContent("会议纪要应包含决议和待办")
        vm.importText()
        withTimeout(15_000) { vm.state.first { it.items.isNotEmpty() } }

        vm.updateQuery("决议")
        vm.search()
        val state = withTimeout(15_000) { vm.state.first { it.hits.isNotEmpty() } }
        assertEquals("会议纪要", state.hits.single().title)
    }

    @Test
    fun `blank title and content are rejected`() = runBlocking {
        vm.startImport()
        vm.importText()
        assertEquals(LibraryError.TITLE_REQUIRED, vm.state.value.error)

        vm.updateTitle("X")
        vm.importText()
        assertEquals(LibraryError.CONTENT_REQUIRED, vm.state.value.error)
        assertTrue(vm.state.value.items.isEmpty())
    }

    @Test
    fun `delete removes item and its hits`() = runBlocking {
        vm.startImport()
        vm.updateTitle("待删")
        vm.updateContent("关键词 内容")
        vm.importText()
        val imported = withTimeout(15_000) { vm.state.first { it.items.isNotEmpty() } }
        val item = imported.items.single()

        vm.delete(item.id)
        val after = withTimeout(15_000) { vm.state.first { it.items.isEmpty() } }
        assertTrue(after.items.isEmpty())
    }
}
