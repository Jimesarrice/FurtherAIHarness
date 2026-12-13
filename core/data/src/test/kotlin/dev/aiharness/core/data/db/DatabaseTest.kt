package dev.aiharness.core.data.db

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.Executors
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Room 数据库的**运行期**验证（不是只看源码）。
 *
 * 覆盖：应用表齐全、唯一索引真的拦重复、外键 CASCADE/SET_NULL 真的生效、
 * append-only 事件日志的 seq 在并发下仍然连续唯一、BLOB 往返按内容相等。
 *
 * 这些是计划书 §5 的硬约束；源码里写了注解不等于 SQLite 真的执行了它，
 * 所以每条都用真实数据库跑一遍。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DatabaseTest {

    private lateinit var db: AiHarnessDatabase
    private val executor = Executors.newSingleThreadExecutor()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java)
            // 单线程执行器：让并发追加测试串行落到同一连接，避免 SQLITE_BUSY 掩盖真正要验的 seq 语义。
            .setQueryExecutor(executor)
            .setTransactionExecutor(executor)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        executor.shutdown()
    }

    // ── 表结构 ────────────────────────────────────────────────────────────────

    @Test
    fun `应用表全部建出且无多余表`() {
        val expected = setOf(
            "providers", "models", "assistants", "sessions", "session_groups", "session_archives", "events",
            "documents", "doc_versions", "meetings", "library_items", "chunks", "downloads",
            "todos", "todo_changes", "todo_reminders",
            "mail_accounts", "mail_headers", "mail_sync_cursors", "mail_index",
            "automation_rules", "automation_runs", "automation_drafts",
            "mail_index_content", "mail_index_docsize", "mail_index_segdir", "mail_index_segments", "mail_index_stat",
        )
        val actual = mutableSetOf<String>()
        db.openHelper.readableDatabase
            // android_metadata 是 Android SQLiteOpenHelper 自建的语言标记表（真机上同样存在），
            // 不属于应用 schema；sqlite_% / room_% 同样是框架内部表。排除后仍做精确集合相等。
            .query(
                "SELECT name FROM sqlite_master WHERE type = 'table' " +
                    "AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'room_%' AND name != 'android_metadata'",
            )
            .use { c -> while (c.moveToNext()) actual += c.getString(0) }
        assertEquals(expected, actual)
    }

    @Test
    fun `自动化只取得已结束会议的标题及纪要可用状态`() = runBlocking {
        val meetings = db.meetingDao()
        meetings.insert(MeetingEntity("done", "Fixture A", null, summaryMd = "private body", status = "done", createdAt = 10))
        meetings.insert(MeetingEntity("stopped", "Fixture B", null, summaryMd = " ", status = "stopped", createdAt = 20))
        meetings.insert(MeetingEntity("active", "Fixture C", null, summaryMd = "private body", status = "recording", createdAt = 30))
        assertEquals(AutomationMeetingMetadata("Fixture A", true), meetings.latestAutomationMeeting(20))
        assertEquals(AutomationMeetingMetadata("Fixture B", false), meetings.latestAutomationMeeting(40))
        assertNull(meetings.latestAutomationMeeting(10))
    }

    @Test
    fun `外键约束已启用`() {
        db.openHelper.readableDatabase.query("PRAGMA foreign_keys").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1, c.getInt(0), "Room 应当打开 foreign_keys，否则 CASCADE 全是摆设")
        }
    }

    @Test
    fun `providers 只存密钥引用不存明文列`() {
        val columns = mutableListOf<String>()
        db.openHelper.readableDatabase.query("PRAGMA table_info(providers)").use { c ->
            while (c.moveToNext()) columns += c.getString(c.getColumnIndexOrThrow("name"))
        }
        assertTrue(columns.contains("key_ref"), "应有 key_ref 列")
        val forbidden = listOf("api_key", "apikey", "key", "secret", "token", "password")
        forbidden.forEach { bad ->
            assertFalse(columns.any { it.equals(bad, ignoreCase = true) }, "providers 不该有明文密钥列 $bad")
        }
    }

    // ── 唯一索引 ──────────────────────────────────────────────────────────────

    @Test
    fun `同一供应商下模型 ID 不可重复`() = runBlocking {
        db.providerDao().insert(provider("p1"))
        db.modelDao().insert(model("m1", "p1", "gpt-x"))
        val threw = runCatching { db.modelDao().insert(model("m2", "p1", "gpt-x")) }.exceptionOrNull()
        assertTrue(threw is SQLiteConstraintException, "应撞唯一索引，实际：$threw")
    }

    @Test
    fun `不同供应商下同名模型可以共存`() = runBlocking {
        db.providerDao().insert(provider("p1"))
        db.providerDao().insert(provider("p2"))
        db.modelDao().insert(model("m1", "p1", "gpt-x"))
        db.modelDao().insert(model("m2", "p2", "gpt-x"))
        // 唯一索引是 (provider_id, model_id) 而不是 model_id 单列。
        assertEquals("gpt-x", db.modelDao().byId("m1")!!.modelId)
        assertEquals("gpt-x", db.modelDao().byId("m2")!!.modelId)
        assertEquals("p1", db.modelDao().byId("m1")!!.providerId)
        assertEquals("p2", db.modelDao().byId("m2")!!.providerId)
    }

    @Test
    fun `同一会话内 seq 不可重复`() = runBlocking {
        db.sessionDao().insert(session("s1"))
        db.eventDao().insert(event("s1", 0))
        val threw = runCatching { db.eventDao().insert(event("s1", 0)) }.exceptionOrNull()
        assertTrue(threw is SQLiteConstraintException, "应撞 (session_id, seq) 唯一索引，实际：$threw")
    }

    @Test
    fun `不同会话的 seq 各自独立`() = runBlocking {
        db.sessionDao().insert(session("s1"))
        db.sessionDao().insert(session("s2"))
        db.eventDao().insert(event("s1", 0))
        db.eventDao().insert(event("s2", 0))
        assertEquals(1, db.eventDao().count("s1"))
        assertEquals(1, db.eventDao().count("s2"))
    }

    // ── 外键行为 ──────────────────────────────────────────────────────────────

    @Test
    fun `删供应商级联删其模型`() = runBlocking {
        db.providerDao().insert(provider("p1"))
        db.modelDao().insert(model("m1", "p1", "a"))
        db.modelDao().insert(model("m2", "p1", "b"))
        db.providerDao().delete(db.providerDao().byId("p1")!!)
        assertNull(db.modelDao().byId("m1"))
        assertNull(db.modelDao().byId("m2"))
    }

    @Test
    fun `删会话级联删其事件`() = runBlocking {
        db.sessionDao().insert(session("s1"))
        EventLog(db).append("s1", "user/message", "{}", 1L)
        db.sessionDao().delete(db.sessionDao().byId("s1")!!)
        assertEquals(0, db.eventDao().count("s1"))
    }

    @Test
    fun `删助手把会话的 assistant_id 置空而不是删会话`() = runBlocking {
        db.assistantDao().insert(assistant("a1"))
        db.sessionDao().insert(session("s1", assistantId = "a1"))
        db.assistantDao().delete(db.assistantDao().byId("a1")!!)
        val s = db.sessionDao().byId("s1")
        assertTrue(s != null, "SET_NULL 不该删掉会话")
        assertNull(s!!.assistantId)
    }

    @Test
    fun `删文档级联删版本`() = runBlocking {
        db.documentDao().insert(document("d1"))
        db.documentDao().insertVersion(DocVersionEntity("v1", "d1", 1, "# hi", 1L))
        db.documentDao().delete(db.documentDao().byId("d1")!!)
        assertEquals(0, db.documentDao().maxVersion("d1"))
    }

    @Test
    fun `删资料条目级联删分块`() = runBlocking {
        db.libraryDao().insert(LibraryItemEntity("i1", "md", "file:///a.md", "A", "[]", 1L))
        db.libraryDao().insertChunks(
            listOf(ChunkEntity("c1", "i1", 0, "hello", byteArrayOf(1, 2, 3), 2)),
        )
        assertEquals(1, db.libraryDao().chunkCount())
        db.libraryDao().delete(db.libraryDao().byId("i1")!!)
        assertEquals(0, db.libraryDao().chunkCount())
    }

    @Test
    fun `插入不存在会话的事件被外键拒绝`() = runBlocking {
        val threw = runCatching { db.eventDao().insert(event("ghost", 0)) }.exceptionOrNull()
        assertTrue(threw is SQLiteConstraintException, "孤儿事件应被拒绝，实际：$threw")
    }

    // ── 事件日志 ──────────────────────────────────────────────────────────────

    @Test
    fun `EventDao 在 API 层面不提供改写通道`() {
        val names = EventDao::class.java.methods.map { it.name.lowercase() }
        assertFalse(names.any { it.startsWith("update") }, "append-only：不该有 update*，实际 $names")
        assertFalse(names.any { it.startsWith("delete") }, "append-only：不该有 delete*，实际 $names")
        assertFalse(names.any { it.startsWith("replace") }, "append-only：不该有 replace*，实际 $names")
        assertTrue(names.contains("insert"))
    }

    @Test
    fun `空会话的 maxSeq 是负一因此首条 seq 为零`() = runBlocking {
        db.sessionDao().insert(session("s1"))
        assertEquals(-1, db.eventDao().maxSeq("s1"))
        EventLog(db).append("s1", "user/message", "{}", 1L)
        assertEquals(0, db.eventDao().list("s1").single().seq)
    }

    @Test
    fun `连续追加得到连续 seq`() = runBlocking {
        db.sessionDao().insert(session("s1"))
        val log = EventLog(db)
        repeat(5) { log.append("s1", "assistant/step", "{\"i\":$it}", it.toLong()) }
        assertEquals(listOf(0, 1, 2, 3, 4), log.history("s1").map { it.seq })
    }

    @Test
    fun `批量追加接着已有最大 seq 继续`() = runBlocking {
        db.sessionDao().insert(session("s1"))
        val log = EventLog(db)
        log.append("s1", "user/message", "{}", 0L)
        val ids = log.appendAll(
            "s1",
            listOf(
                Triple("assistant/step", "{}", 1L),
                Triple("tool/approval", "{}", 2L),
                Triple("turn/end", "{}", 3L),
            ),
        )
        assertEquals(3, ids.size)
        assertEquals(listOf(0, 1, 2, 3), log.history("s1").map { it.seq })
        assertEquals(listOf("user/message", "assistant/step", "tool/approval", "turn/end"), log.history("s1").map { it.type })
    }

    @Test
    fun `并发追加不产生重复或空洞 seq`() = runBlocking {
        db.sessionDao().insert(session("s1"))
        val log = EventLog(db)
        val n = 40
        val jobs = (0 until n).map { i ->
            async { log.append("s1", "assistant/step", "{\"i\":$i}", i.toLong()) }
        }
        jobs.awaitAll()
        val seqs = log.history("s1").map { it.seq }
        assertEquals(n, seqs.size)
        assertEquals((0 until n).toList(), seqs, "并发下 seq 必须仍是 0..n-1 的连续序列")
        assertEquals(n, seqs.toSet().size)
    }

    @Test
    fun `事件载荷原样往返`() = runBlocking {
        db.sessionDao().insert(session("s1"))
        val payload = """{"text":"中文与 emoji 🚀","n":42}"""
        EventLog(db).append("s1", "user/message", payload, 123L)
        val e = db.eventDao().list("s1").single()
        assertEquals(payload, e.payloadJson)
        assertEquals(123L, e.createdAt)
        assertEquals("user/message", e.type)
    }

    // ── BLOB ──────────────────────────────────────────────────────────────────

    @Test
    fun `embedding BLOB 按内容往返且 equals 生效`() = runBlocking {
        db.libraryDao().insert(LibraryItemEntity("i1", "pdf", "file:///a.pdf", "A", "[]", 1L))
        val bytes = byteArrayOf(0, 1, 2, 127, -128, -1)
        db.libraryDao().insertChunks(listOf(ChunkEntity("c1", "i1", 0, "t", bytes, 1)))
        val back = db.libraryDao().chunks("i1").single()
        assertTrue(bytes.contentEquals(back.embeddingBlob), "BLOB 往返内容必须一致")
        // 同内容不同实例必须判相等（data class 默认对 ByteArray 是引用相等，这里显式修过）。
        assertEquals(ChunkEntity("c1", "i1", 0, "t", bytes.copyOf(), 1), back)
        assertEquals(ChunkEntity("c1", "i1", 0, "t", bytes.copyOf(), 1).hashCode(), back.hashCode())
    }

    @Test
    fun `空 embedding 允许为 null`() = runBlocking {
        db.libraryDao().insert(LibraryItemEntity("i1", "txt", "file:///a.txt", "A", "[]", 1L))
        db.libraryDao().insertChunks(listOf(ChunkEntity("c1", "i1", 0, "t", null, 0)))
        assertNull(db.libraryDao().chunks("i1").single().embeddingBlob)
    }

    // ── 下载断点续传 ──────────────────────────────────────────────────────────

    @Test
    fun `resumable 只返回未完成的下载`() = runBlocking {
        val dao = db.downloadDao()
        dao.insert(download("d1", "pending"))
        dao.insert(download("d2", "running"))
        dao.insert(download("d3", "paused"))
        dao.insert(download("d4", "done"))
        dao.insert(download("d5", "failed"))
        dao.insert(download("d6", "verifying"))
        assertEquals(setOf("d1", "d2", "d3"), dao.resumable().map { it.id }.toSet())
    }

    @Test
    fun `updateOffset 只改偏移与时间`() = runBlocking {
        val dao = db.downloadDao()
        dao.insert(download("d1", "running", offset = 10))
        dao.updateOffset("d1", 4096, 999L)
        val d = dao.byId("d1")!!
        assertEquals(4096L, d.offset)
        assertEquals(999L, d.updatedAt)
        assertEquals("running", d.status)
    }

    // ── 构造辅助 ──────────────────────────────────────────────────────────────

    private fun provider(id: String) = ProviderEntity(id, "P$id", "openai", "https://x.test/v1", null, "{}", 1L)

    private fun model(id: String, providerId: String, modelId: String) =
        ModelEntity(id, providerId, modelId, modelId, "{}", "{}", true, 1L)

    private fun assistant(id: String) = AssistantEntity(id, "A$id", "prompt", null, "medium", "[]", 8192, null)

    private fun session(id: String, assistantId: String? = null) =
        SessionEntity(id, assistantId, "S$id", null, "{}", false, 1L, 1L)

    private fun event(sessionId: String, seq: Int) = EventEntity(0, sessionId, seq, "user/message", "{}", 1L)

    private fun document(id: String) = DocumentEntity(id, null, "D$id", "# body", 1L, 1L)

    private fun download(id: String, status: String, offset: Long = 0) =
        DownloadEntity(id, "https://x.test/f", "/data/f", offset, null, 100, status, 1L)
}