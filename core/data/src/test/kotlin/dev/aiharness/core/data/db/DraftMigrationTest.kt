package dev.aiharness.core.data.db

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.util.TableInfo
import androidx.room.withTransaction
import dev.aiharness.core.data.automation.AutomationDraft
import dev.aiharness.core.data.automation.AutomationRule
import dev.aiharness.core.data.automation.AutomationRun
import dev.aiharness.core.data.session.SessionEventCodec
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.session.SessionEvent
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DraftMigrationTest {
    private val userEvent = EventEntity(37, "old", 0, "user/message", "{\"content\":\"历史输入\"}", 1)
    private val unknownEvent = EventEntity(48, "old", 3, "fixture/future", "{ \"opaque\" : [1,2] }", 2)
    private val draftSources = SessionEventCodec.encode(SessionEvent.DraftSources("fixture-revision", setOf(LocalContentSource.RECORDING)))
    private val draftEvent = EventEntity(51, "old", 5, draftSources.type, draftSources.payloadJson, 6)

    @Test fun `v6 migration preserves original rows and matches fresh v7 schema`() { verifyUpgrade(6) }
    @Test fun `v1 migration preserves legacy data across both upgrades`() { verifyUpgrade(1) }
    @Test fun `v2 migration preserves existing drafts and temporary flag`() { verifyUpgrade(2) }
    @Test fun `v3 migration retains todos and their undo journal without backfilling alarms`() { verifyUpgrade(3) }

    @Test fun `v4 migration retains reminders and creates mail tables`() { verifyUpgrade(4) }

    @Test fun `v5 migration preserves synced mail and adds idempotent automation and expiring drafts`() { verifyUpgrade(5) }

    private fun verifyUpgrade(version: Int): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "m$version-${java.util.UUID.randomUUID().toString().take(8)}.db"
        try {
            verifyFileUpgrade(context, name, version)
        } finally {
            context.deleteDatabase(name)
        }
    }

    private suspend fun verifyFileUpgrade(context: Context, name: String, version: Int) {
        val schema = context.assets.open("dev.aiharness.core.data.db.AiHarnessDatabase/$version.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val entities = schema.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val table = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                            val indices = entity.optJSONArray("indices") ?: org.json.JSONArray()
                            for (j in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                            }
                        }
                        val setup = schema.getJSONArray("setupQueries")
                        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        helper.writableDatabase.execSQL("INSERT INTO assistants (id, name, system_prompt, thinking_level, tool_set_json, context_limit) VALUES ('fixture-assistant', 'Fixture', '', 'medium', '[]', 8192)")
        helper.writableDatabase.execSQL("INSERT INTO sessions (id, assistant_id, title, model_ref, settings_json, pinned, created_at, updated_at) VALUES ('old', 'fixture-assistant', '历史标题', 'm1', '{\"fixture\":true}', 1, 1, 2)")
        val rawEvents = listOf(userEvent, unknownEvent) + if (version == 6) listOf(draftEvent) else emptyList()
        rawEvents.forEach { event ->
            helper.writableDatabase.execSQL("INSERT INTO events (id, session_id, seq, type, payload_json, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                arrayOf(event.id, event.sessionId, event.seq, event.type, event.payloadJson, event.createdAt))
        }
        helper.writableDatabase.execSQL("INSERT INTO providers (id, name, api_type, base_url, key_ref, headers_json, created_at) VALUES ('fixture-provider', 'Fixture', 'openai', 'https://example.invalid/v1', 'fixture-key-ref', '{}', 1)")
        helper.writableDatabase.execSQL("INSERT INTO models (id, provider_id, model_id, display_name, capabilities_json, user_overrides_json, enabled, added_at) VALUES ('m1', 'fixture-provider', 'fixture-model', 'Fixture model', '{}', '{}', 1, 1)")
        helper.writableDatabase.execSQL("INSERT INTO documents (id, folder_id, title, content_md, created_at, updated_at) VALUES ('fixture-doc', NULL, '历史文档', '现有正文', 1, 2)")
        helper.writableDatabase.execSQL("INSERT INTO doc_versions (id, doc_id, version, content_md, created_at) VALUES ('fixture-version', 'fixture-doc', 1, '历史正文', 1)")
        if (version >= 2) {
            helper.writableDatabase.execSQL("UPDATE sessions SET draft_text = ?, temporary = 1 WHERE id = 'old'", arrayOf("v2 草稿"))
        }
        if (version >= 3) {
            helper.writableDatabase.execSQL("INSERT INTO todos (id, details_json, due_at, created_at, updated_at, row_version) VALUES ('fixture-todo', ?, 100, 1, 2, 1)", arrayOf("""{"title":"v3 task","dueAt":100}"""))
            helper.writableDatabase.execSQL("INSERT INTO todo_changes (id, todo_id, action, created_at, after_version) VALUES ('fixture-undo', 'fixture-todo', 'CREATE', 2, 1)")
        }
        if (version >= 4) helper.writableDatabase.execSQL("INSERT INTO todo_reminders (todo_id, due_at, fire_at, token, state) VALUES ('fixture-todo', 100, 100, 'fixture-reminder', 'scheduled')")
        if (version >= 5) {
            helper.writableDatabase.execSQL("INSERT INTO mail_accounts (id, alias, address, preset, key_ref) VALUES ('fixture-mail', 'Fixture', 'x@example.test', 'QQ', 'fixture-ref')")
            helper.writableDatabase.execSQL("INSERT INTO mail_headers (rowid, account_id, folder, remote_id, subject, sender, received_at, is_read) VALUES (1, 'fixture-mail', 'INBOX', '1', 'Fixture subject', 'y@example.test', 100, 0)")
            helper.writableDatabase.execSQL("INSERT INTO mail_index (rowid, subject, sender, body) VALUES (1, 'Fixture subject', 'y@example.test', 'Fixture preserved content')")
        }
        if (version == 6) {
            helper.writableDatabase.execSQL("INSERT INTO meetings (id, title, audio_path, transcript_json, summary_md, status, created_at) VALUES ('meeting-old', 'Fixture meeting', 'fixture.flac', '[]', 'fixture minutes', 'done', 7)")
            helper.writableDatabase.execSQL("INSERT INTO automation_rules VALUES ('v6-rule', 'Synthetic', 'MORNING', 'daily', '{}', 1, 8, 9)")
            helper.writableDatabase.execSQL("INSERT INTO automation_runs VALUES ('v6-rule', 10, 11, 12, 'DONE', 0, NULL, 'fixture summary')")
            helper.writableDatabase.execSQL("INSERT INTO automation_drafts VALUES ('v6-draft', 'v6-rule', 'doc_write', '{}', 13, 14)")
        }
        helper.close()
        fun open() = Room.databaseBuilder(context, AiHarnessDatabase::class.java, name)
            .addMigrations(*AiHarnessDatabase.ALL_MIGRATIONS).allowMainThreadQueries().build()
        val upgraded = open()
        try {
            assertEquals(SessionEntity(
                id = "old", assistantId = "fixture-assistant", title = "历史标题", modelRef = "m1",
                settingsJson = "{\"fixture\":true}", pinned = true, createdAt = 1, updatedAt = 2,
                draftText = if (version >= 2) "v2 草稿" else "", temporary = version >= 2,
                lastUsedAt = 2,
            ), upgraded.sessionDao().byId("old"))
            assertEquals(rawEvents, upgraded.eventDao().list("old"))
            assertEquals(emptyList(), upgraded.sessionGroupDao().ids())
            if (version == 6) {
                val draft = dev.aiharness.core.data.repo.SessionRepository(upgraded).draft("old")
                assertEquals(setOf(LocalContentSource.RECORDING), draft.localSources)
                assertEquals("fixture-revision", draft.revision)
            }
            upgraded.sessionDao().setDraft("old", "未发送\n第二行  ", 3)
        } finally { upgraded.close() }
        val reopened = open()
        try {
            assertEquals("未发送\n第二行  ", reopened.sessionDao().byId("old")!!.draftText)
            assertEquals(rawEvents, reopened.eventDao().list("old"))
            assertEquals(2L, reopened.sessionDao().byId("old")?.lastUsedAt)
            assertEquals("fixture-key-ref", reopened.providerDao().byId("fixture-provider")?.keyRef)
            assertEquals("fixture-provider", reopened.modelDao().byId("m1")?.providerId)
            assertEquals("现有正文", reopened.documentDao().byId("fixture-doc")?.contentMd)
            assertEquals("历史正文", reopened.documentDao().versionNumber("fixture-doc", 1)?.contentMd)
            if (version >= 3) {
                assertEquals(100L, reopened.todoDao().byId("fixture-todo")?.dueAt)
                assertEquals(1L, reopened.todoDao().findUndo("fixture-todo", "fixture-undo")?.afterVersion)
                assertEquals(if (version >= 4) listOf("fixture-reminder") else emptyList(), reopened.todoReminderDao().all().map { it.token })
            }
            assertEquals(7, reopened.openHelper.readableDatabase.version)
            if (version == 6) verifyV7(reopened, context)
            if (version == 4) assertEquals(emptyList(), reopened.mailDao().accounts())
            if (version == 5) {
                assertEquals("Fixture subject", reopened.mailDao().localUnreadSubjects(10).single())
                assertEquals(1, reopened.mailDao().localUnreadCount())
                assertEquals("Fixture preserved content", reopened.mailDao().indexed("fixture-mail", "INBOX", "1")?.body)
                val dao = reopened.automationDao()
                assertEquals(emptyList(), dao.rules())
                dao.insertRule(dev.aiharness.core.data.automation.AutomationRule("fixture", "Fixture", "MORNING", "daily", "{}", true, 100, 100))
                val pending = dev.aiharness.core.data.automation.AutomationRun("fixture", 200, 202, null, "INTERRUPTED", false, null, "")
                kotlin.test.assertTrue(dao.claim(pending) > 0L)
                assertEquals(-1L, dao.claim(pending))
                dao.closeInterrupted(300)
                assertEquals(pending.copy(endedAt = 300L, errorCode = "PROCESS_INTERRUPTED"), dao.runs("fixture", 1).single())
                val draft = dev.aiharness.core.data.automation.AutomationDraft("draft", "fixture", "doc_write", "{}", 400, 500)
                dao.insertDrafts(listOf(draft))
                assertEquals(draft, dao.activeDraft("draft", 499))
                assertEquals(null, dao.activeDraft("draft", 500))
                assertEquals(0, dao.consumeDraft("draft", 500))
                dao.expireDrafts(500)
                assertEquals(null, dao.activeDraft("draft", 499))
            }
        }
        finally { reopened.close(); context.deleteDatabase(name) }
    }

    private suspend fun verifyV7(upgraded: AiHarnessDatabase, context: Context) {
        assertEquals(AutomationRule("v6-rule", "Synthetic", "MORNING", "daily", "{}", true, 8, 9), upgraded.automationDao().rule("v6-rule"))
        assertEquals(AutomationRun("v6-rule", 10, 11, 12, "DONE", false, null, "fixture summary"), upgraded.automationDao().runs("v6-rule", 1).single())
        assertEquals(AutomationDraft("v6-draft", "v6-rule", "doc_write", "{}", 13, 14), upgraded.automationDao().activeDraft("v6-draft", 13))
        assertEquals(MeetingEntity("meeting-old", "Fixture meeting", "fixture.flac", "[]", "fixture minutes", "done", 7), upgraded.meetingDao().byId("meeting-old"))
        val sql = upgraded.openHelper.writableDatabase
        sql.query("PRAGMA foreign_keys").use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) }
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        val fresh = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).allowMainThreadQueries().build()
        try {
            val freshSql = fresh.openHelper.writableDatabase
            assertEquals(7, freshSql.version)
            for (table in listOf("sessions", "events", "session_groups", "session_archives")) {
                assertEquals(TableInfo.read(freshSql, table), TableInfo.read(sql, table), table)
            }
        } finally { fresh.close() }

        val sessions = upgraded.sessionDao()
        val groups = upgraded.sessionGroupDao()
        val archives = upgraded.sessionArchiveDao()
        assertFailsWith<SQLiteConstraintException> { sessions.setGroup("old", "missing") }
        groups.insert(SessionGroupEntity("group", "Fixture", 4))
        assertEquals(1, sessions.setGroup("old", "group"))
        assertEquals(1, groups.delete("group"))
        assertEquals(null, sessions.byId("old")?.groupId)
        assertEquals(3, upgraded.eventDao().count("old"))
        upgraded.assistantDao().delete(checkNotNull(upgraded.assistantDao().byId("fixture-assistant")))
        assertEquals(null, sessions.byId("old")?.assistantId)

        val archive = SessionArchiveEntity("old", "Fixture", 8, "synthetic.zip", 1, 123, "a".repeat(64))
        upgraded.withTransaction {
            archives.insert(archive)
            sessions.delete(checkNotNull(sessions.byId("old")))
        }
        assertEquals(archive, archives.bySessionId("old"))
        assertEquals(0, upgraded.eventDao().count("old"))
        assertEquals(1, archives.delete(archive))
        assertEquals(null, archives.bySessionId("old"))
    }
}
