package dev.aiharness.core.data.workspace

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.ChunkEntity
import dev.aiharness.core.data.db.LibraryItemEntity
import dev.aiharness.core.data.db.MeetingEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomWorkspaceStoreTest {

    private lateinit var db: AiHarnessDatabase
    private lateinit var store: RoomWorkspaceStore
    private var now = 100L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = RoomWorkspaceStore(db) { now }
    }

    @After
    fun tearDown() = db.close()

    @Test fun `undo tokens survive store recreation and refuse later changes`()=runBlocking {
        val first=store.writeDoc("undo fixture","original");assertNotNull(first.undoToken)
        now=200;val edit=store.editDoc(first.id,"edited")!!;assertNotNull(edit.undoToken)
        val recreated=RoomWorkspaceStore(db){now}
        assertTrue(recreated.hasDocUndo(edit.undoToken!!));recreated.undoDoc(edit.undoToken!!)
        assertEquals("original",store.readDoc(first.id)?.content)
        assertTrue(runCatching{recreated.undoDoc(edit.undoToken!!)}.isFailure)
        val conflict=store.editDoc(first.id,"next")!!;store.editDoc(first.id,"user changed")
        assertTrue(runCatching{recreated.undoDoc(conflict.undoToken!!)}.isFailure)
        val created=store.writeDoc("new fixture","new");recreated.undoDoc(created.undoToken!!);assertNull(store.readDoc(created.id))
    }
    @Test
    fun `write creates version one and read by title or id`() = runBlocking {
        val doc = store.writeDoc("周报", "本周完成 B16。")
        assertEquals(1, doc.version)
        assertEquals("周报", store.readDoc("周报")?.title)
        assertEquals("本周完成 B16。", store.readDoc(doc.id)?.content)
        assertEquals(listOf("周报"), store.listDocs().map { it.title })
        assertEquals(1, db.documentDao().maxVersion(doc.id))
    }

    @Test
    fun `same title updates and appends version`() = runBlocking {
        val first = store.writeDoc("周报", "v1")
        now = 200
        val second = store.writeDoc("周报", "v2")
        assertEquals(first.id, second.id)
        assertEquals(2, second.version)
        assertEquals(200L, second.updatedAt)
        assertEquals(1, store.listDocs().size)
        assertEquals(2, db.documentDao().maxVersion(first.id))
    }

    @Test
    fun `edit appends version and delete cascades`() = runBlocking {
        val doc = store.writeDoc("方案", "v1")
        val edited = store.editDoc(doc.id, "v2")
        assertNotNull(edited)
        assertEquals(2, edited.version)
        assertEquals("v2", store.readDoc(doc.id)?.content)
        assertEquals(2, db.documentDao().maxVersion(doc.id))

        store.deleteDoc(doc.id)
        assertNull(store.readDoc(doc.id))
        assertEquals(0, db.documentDao().maxVersion(doc.id))
    }

    @Test
    fun `validation rejects blank title and content`() = runBlocking {
        val failures = listOf(
            runCatching { store.writeDoc("", "x") },
            runCatching { store.writeDoc("a", "  ") },
        )
        assertTrue(failures.all { it.isFailure })
        assertNull(store.editDoc("missing", "x"))
        assertNull(store.editDoc("missing", "  "))
    }

    @Test
    fun `library search ranks title and chunk hits with sources`() = runBlocking {
        db.libraryDao().insert(
            LibraryItemEntity("i1", "md", "file://1", "会议纪要模板", "[]", 1)
        )
        db.libraryDao().insert(
            LibraryItemEntity("i2", "md", "file://2", "产品说明", "[]", 1)
        )
        db.libraryDao().insertChunks(
            listOf(
                ChunkEntity("c1", "i1", 0, "普通模板内容", null, 4),
                ChunkEntity("c2", "i2", 0, "会议纪要应包含决议和待办", null, 8),
            )
        )

        val hits = store.searchLibrary("会议纪要", 5)
        assertEquals(listOf("i1", "i2"), hits.map { it.itemId })
        assertTrue(hits[0].score > hits[1].score)
        assertTrue(hits[1].snippet.contains("会议纪要"))
        assertTrue(store.searchLibrary("不存在", 5).isEmpty())
        assertTrue(store.searchLibrary("  ", 5).isEmpty())
    }

    @Test
    fun `meeting create update summary delete`() = runBlocking {
        val meeting = store.createMeeting("周会", "讨论了 B17 进度")
        assertEquals("周会", store.readMeeting(meeting.id)?.title)
        assertTrue(store.readMeeting(meeting.id)?.summary.isNullOrEmpty())

        val updated = store.updateMeetingSummary(meeting.id, "结论：继续 B17")
        assertEquals("结论：继续 B17", updated?.summary)
        assertEquals("结论：继续 B17", store.readMeeting(meeting.id)?.summary)

        store.deleteMeeting(meeting.id)
        assertNull(store.readMeeting(meeting.id))
    }

    @Test
    fun `meeting create validates blank fields`() = runBlocking {
        assertTrue(runCatching { store.createMeeting("", "x") }.isFailure)
        assertTrue(runCatching { store.createMeeting("t", " ") }.isFailure)
    }

    @Test
    fun `meeting read returns latest by title and list`() = runBlocking {
        db.meetingDao().insert(
            MeetingEntity("m1", "周会", null, "转写一", "纪要一", "done", 10)
        )
        db.meetingDao().insert(
            MeetingEntity("m2", "评审会", null, "转写二", "纪要二", "done", 20)
        )
        assertEquals("评审会", store.readMeeting(null)?.title)
        assertEquals("转写一", store.readMeeting("周会")?.transcript)
        assertEquals(listOf("评审会", "周会"), store.listMeetings().map { it.title })
        assertNull(store.readMeeting("不存在"))
    }
}
