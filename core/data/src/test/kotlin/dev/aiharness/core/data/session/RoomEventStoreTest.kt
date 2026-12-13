package dev.aiharness.core.data.session

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.ToolCallRef
import dev.aiharness.core.session.MessageProjection
import dev.aiharness.core.session.SessionEvent
import kotlinx.coroutines.runBlocking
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
class RoomEventStoreTest {

    private lateinit var db: AiHarnessDatabase
    private lateinit var store: RoomEventStore
    private var now = 1_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = RoomEventStore(db) { now }
        runBlocking {
            db.sessionDao().insert(SessionEntity("s1", null, "会话一", null, createdAt = 1, updatedAt = 1))
            db.sessionDao().insert(SessionEntity("s2", null, "会话二", null, createdAt = 1, updatedAt = 1))
        }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `seq is monotonic per session and sessions are isolated`() {
        val a1 = store.append("s1", SessionEvent.UserMessage("a1"))
        val b1 = store.append("s2", SessionEvent.UserMessage("b1"))
        val a2 = store.append("s1", SessionEvent.AssistantStep("a2"))

        assertEquals(0L, a1.seq)
        assertEquals(0L, b1.seq)
        assertEquals(1L, a2.seq)

        assertEquals(2, store.events("s1").size)
        assertEquals(1, store.events("s2").size)
        assertTrue(store.events("s1").none { it.sessionId != "s1" })
    }

    @Test
    fun `append preserves order and timestamps`() {
        store.append("s1", SessionEvent.TurnStart("t1"))
        now = 2_000L
        store.append("s1", SessionEvent.UserMessage("hi"))
        now = 3_000L
        store.append("s1", SessionEvent.TurnEnd("t1", "complete"))

        val events = store.events("s1")
        assertEquals(listOf(0L, 1L, 2L), events.map { it.seq })
        assertEquals(listOf(1_000L, 2_000L, 3_000L), events.map { it.timestamp })
        assertEquals(
            listOf(SessionEvent.TurnStart("t1"), SessionEvent.UserMessage("hi"), SessionEvent.TurnEnd("t1", "complete")),
            events.map { it.event },
        )
    }

    @Test
    fun `projection over persisted events rebuilds conversation`() {
        store.append("s1", SessionEvent.TurnStart("t1"))
        store.append("s1", SessionEvent.UserMessage("算一下 23*45"))
        store.append(
            "s1",
            SessionEvent.AssistantStep(
                "我来计算。",
                toolCalls = listOf(ToolCallRef("c1", "calculate", """{"expression":"23*45"}""")),
            ),
        )
        store.append("s1", SessionEvent.ToolResult("c1", "1035"))
        store.append("s1", SessionEvent.AssistantStep("答案是 1035。"))
        store.append("s1", SessionEvent.TurnEnd("t1", "complete"))

        val messages = MessageProjection.deriveMessages(store.events("s1"))
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT), messages.map { it.role })
        assertEquals("1035", messages[2].content)
        assertEquals("c1", messages[2].toolCallId)
        assertEquals("答案是 1035。", messages[3].content)
    }

    @Test
    fun `only accepted user inputs and not ordinary appends mark a session used`() = runBlocking {
        val queued = SessionEvent.InboxPut(dev.aiharness.core.session.PendingInput("first", "queued"))
        store.appendUserInput("s1", queued)
        assertEquals(1_000L, db.sessionDao().byId("s1")?.lastUsedAt)
        now = 2_000L
        store.append("s1", queued.copy(input = queued.input.copy(nextStep = true)))
        store.append("s1", SessionEvent.UserMessage("queued", inboxId = "first"))
        store.append("s1", SessionEvent.AssistantStep("reply"))
        assertEquals(1_000L, db.sessionDao().byId("s1")?.lastUsedAt)
        store.appendUserInput("s1", SessionEvent.UserMessage("new input"))
        assertEquals(2_000L, db.sessionDao().byId("s1")?.lastUsedAt)
        assertEquals(1L, db.sessionDao().byId("s1")?.updatedAt)
        assertEquals(1L, db.sessionDao().byId("s2")?.lastUsedAt)
    }

    @Test
    fun `accepted input and recency roll back together if either write fails`() = runBlocking {
        val sql = db.openHelper.writableDatabase
        val message = SessionEvent.UserMessage("test")
        sql.execSQL("CREATE TRIGGER fail_event BEFORE INSERT ON events BEGIN SELECT RAISE(ABORT, 'synthetic event failure'); END")
        kotlin.test.assertFailsWith<android.database.sqlite.SQLiteConstraintException> { store.appendUserInput("s1", message) }
        assertEquals(1L, db.sessionDao().byId("s1")?.lastUsedAt)
        assertTrue(store.events("s1").isEmpty())
        sql.execSQL("DROP TRIGGER fail_event")
        sql.execSQL("CREATE TRIGGER fail_use BEFORE UPDATE OF last_used_at ON sessions BEGIN SELECT RAISE(ABORT, 'synthetic recency failure'); END")
        kotlin.test.assertFailsWith<android.database.sqlite.SQLiteConstraintException> { store.appendUserInput("s1", message) }
        assertEquals(1L, db.sessionDao().byId("s1")?.lastUsedAt)
        assertTrue(store.events("s1").isEmpty())
    }

    @Test
    fun `replacement turn rolls back rewind on failure and commits input with the repaired prefix`() = runBlocking {
        val keep = store.append("s1", SessionEvent.UserMessage("retained input"))
        val old = store.append("s1", SessionEvent.UserMessage("old input"))
        store.append("s1", SessionEvent.AssistantStep("old answer"))
        val before = store.events("s1")
        val rewind = SessionEvent.HistoryRewind(old.seq)
        val repair = SessionEvent.TurnEnd("retained", "interrupted_recovered")
        val start = SessionEvent.TurnStart("replacement")
        val input = SessionEvent.UserMessage("edited input")
        val turn = dev.aiharness.core.session.RewrittenTurn(rewind, listOf(repair),
            SessionEvent.CompactionSummary("retained summary", keep.seq), SessionEvent.ModelSelection("fixture"),
            start, input, markUsed = true)
        val sql = db.openHelper.writableDatabase
        for (type in listOf(SessionEventTypes.HISTORY_REWIND, SessionEventTypes.USER_MESSAGE)) {
            sql.execSQL("CREATE TRIGGER fail_rewrite BEFORE INSERT ON events WHEN NEW.type = '$type' BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END")
            kotlin.test.assertFailsWith<android.database.sqlite.SQLiteConstraintException> { store.appendRewrittenTurn("s1", turn) }
            assertEquals(before, store.events("s1"))
            assertEquals(1L, db.sessionDao().byId("s1")?.lastUsedAt)
            sql.execSQL("DROP TRIGGER fail_rewrite")
        }
        val savedStart = store.appendRewrittenTurn("s1", turn)
        val added = store.events("s1").drop(before.size)
        assertEquals(listOf(rewind, repair, turn.summary?.copy(maskThroughSeq = added[1].seq), turn.selection, start, input), added.map { it.event })
        assertEquals(savedStart, added[4])
        assertEquals(now, db.sessionDao().byId("s1")?.lastUsedAt)
        assertEquals(listOf("[对话摘要]\nretained summary", "edited input"), MessageProjection.deriveMessages(store.events("s1")).map { it.content })
    }

    @Test
    fun `unknown persisted event is skipped without breaking projection`() {
        store.append("s1", SessionEvent.UserMessage("保留"))
        runBlocking {
            db.eventDao().insert(
                dev.aiharness.core.data.db.EventEntity(
                    sessionId = "s1",
                    seq = 99,
                    type = "future/event",
                    payloadJson = """{"whatever":true}""",
                    createdAt = 9_999L,
                )
            )
        }
        val events = store.events("s1")
        assertEquals(1, events.size)
        assertEquals(SessionEvent.UserMessage("保留"), events.single().event)
    }
}
