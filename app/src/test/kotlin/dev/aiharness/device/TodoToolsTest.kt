package dev.aiharness.device

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.di.DataModule
import dev.aiharness.core.data.todo.TodoDetails
import dev.aiharness.core.data.todo.TodoRecurrenceAnchor
import dev.aiharness.core.data.todo.TodoRepository
import dev.aiharness.core.data.todo.TodoSource
import dev.aiharness.core.data.todo.TodoSubtask
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.TodoToolNames
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class TodoToolsTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private suspend fun withDatabase(block: suspend (AiHarnessDatabase) -> Unit) {
        val database = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
        try {
            block(database)
        } finally {
            database.close()
        }
    }

    @Test fun strictValidationDoesNotReadOrWrite() = runBlocking {
        withDatabase { db ->
            val repo = DataModule.todoRepository(db)
            var attempted = 0
            val guarded = object : TodoRepository by repo {
                private fun unexpected(): Nothing { attempted++; error("DAO must not run") }
                override suspend fun create(details: TodoDetails) = unexpected()
                override suspend fun queryPage(scope: dev.aiharness.core.data.todo.TodoQueryScope, offset: Int, limit: Int) = unexpected()
            }
            val statuses = mutableListOf<TodoAuditStatus>()
            val tools = TodoTools(guarded) { _, _, _, status -> statuses += status }.definitions.associateBy { it.name }
            val bad = listOf(
                TodoToolNames.CREATE to """{"title":"ok","title":"duplicate"}""",
                TodoToolNames.CREATE to """{"title":"ok","source":"MEETING"}""",
                TodoToolNames.CREATE to """{"title":12}""",
                TodoToolNames.QUERY to """{"scope":"open","limit":"2"}""",
                TodoToolNames.QUERY to """{"scope":"open","limit":11}""",
                TodoToolNames.QUERY to """{"scope":"open","offset":1.0}""",
                TodoToolNames.QUERY to """{"scope":"all"}""",
            )
            for ((name, raw) in bad) assertTrue(tools.getValue(name).executor.execute(raw).isError)
            assertEquals(0, attempted)
            assertEquals(List(bad.size) { TodoAuditStatus.INVALID }, statuses)
        }
    }

    @Test fun auditFailureAfterRoomCommitDoesNotTurnReceiptIntoError() = runBlocking {
        withDatabase { db ->
            val repo = DataModule.todoRepository(db)
            val original = repo.create(TodoDetails("synthetic", note = "private-note", dueAt = 100L,
                source = TodoSource.MEETING, sourceRef = "private-link", subtasks = listOf(TodoSubtask("private-subtask")))).todo
            val tools = TodoTools(repo) { _, _, _, _ -> error("audit unavailable") }.definitions.associateBy { it.name }
            val update = tools.getValue(TodoToolNames.UPDATE)
            val raw = """{"todo_id":"${original.id}","version":${original.version},"title":"revised","due_at":null}"""
            val summary = checkNotNull(update.approvalSummary).invoke(raw)
            assertTrue(summary.contains("due_at = null") && summary.contains(original.id) && summary.contains("version = ${original.version}"))
            val receipt = update.executor.execute(raw)
            assertFalse(receipt.isError)
            assertEquals(setOf(LocalContentSource.TODO), receipt.localSources)
            assertEquals(original.details.copy(title = "revised", dueAt = null), repo.get(original.id)?.details)
            assertTrue(update.executor.execute(raw).isError) // stale CAS
            val query = tools.getValue(TodoToolNames.QUERY).executor.execute("""{"scope":"open"}""")
            assertFalse(query.isError)
            val item = Json.parseToJsonElement(query.content).jsonObject.getValue("items").jsonArray.single().jsonObject
            assertEquals("revised", item.getValue("title_summary").jsonPrimitive.content)
            assertEquals(setOf("title_summary", "todo_id", "version", "completed_at", "deleted_at", "due_at"), item.keys)
            assertFalse(query.content.contains("private-"))
        }
    }

    @Test fun completionReceiptDistinguishesAnAdvanceAndPatchesUseRepositoryRecurrenceRules() = runBlocking {
        withDatabase { db ->
            val repo = DataModule.todoRepository(db)
            val deadline = System.currentTimeMillis() + 86_400_000L
            val original = repo.create(TodoDetails("synthetic series", dueAt = deadline, recurrenceRule = "FREQ=DAILY",
                recurrenceAnchor = TodoRecurrenceAnchor(deadline, "UTC"))).todo
            val tools = TodoTools(repo) { _, _, _, _ -> }.definitions.associateBy { it.name }
            val complete = tools.getValue(TodoToolNames.COMPLETE)
            val update = tools.getValue(TodoToolNames.UPDATE)
            val completeArgs = """{"todo_id":"${original.id}","version":${original.version}}"""
            assertTrue(checkNotNull(complete.approvalSummary)(completeArgs).contains("推进到下一次"))
            val receipt = complete.executor.execute(completeArgs)
            assertFalse(receipt.isError)
            val advanced = Json.parseToJsonElement(receipt.content).jsonObject
            assertEquals("advanced_to_next_occurrence", advanced.getValue("completion").jsonPrimitive.content)
            assertEquals("null", advanced.getValue("completed_at").jsonPrimitive.content)
            assertEquals((deadline + 86_400_000L).toString(), advanced.getValue("due_at").jsonPrimitive.content)
            assertEquals(original.details.recurrenceAnchor, repo.get(original.id)?.details?.recurrenceAnchor)

            val moved = deadline + 42
            val moveArgs = """{"todo_id":"${original.id}","version":${original.version + 1},"due_at":$moved}"""
            assertFalse(update.executor.execute(moveArgs).isError)
            assertEquals(TodoRecurrenceAnchor(moved, "UTC"), repo.get(original.id)?.details?.recurrenceAnchor)
            val clearArgs = """{"todo_id":"${original.id}","version":${original.version + 2},"due_at":null}"""
            assertTrue(checkNotNull(update.approvalSummary)(clearArgs).contains("停用已启用的重复"))
            assertFalse(update.executor.execute(clearArgs).isError)
            val cleared = checkNotNull(repo.get(original.id))
            assertNull(cleared.details.recurrenceAnchor)
            assertNull(cleared.details.recurrenceRule)
            val doneArgs = """{"todo_id":"${original.id}","version":${cleared.version}}"""
            val done = complete.executor.execute(doneArgs)
            assertFalse(done.isError)
            assertEquals("completed", Json.parseToJsonElement(done.content).jsonObject.getValue("completion").jsonPrimitive.content)
        }
    }

    @Test fun persistedToolAuditContainsOnlyMetadataAndNoUndoToken() = runBlocking {
        context.deleteDatabase("tool-audit.db")
        withDatabase { db -> ToolAuditStore(context).use { audit ->
            val tool = TodoTools(DataModule.todoRepository(db), audit).definitions.single { it.name == TodoToolNames.CREATE }
            val receipt = tool.executor.execute("""{"title":"fixture-title","note":"fixture-note"}""")
            assertFalse(receipt.isError)
            val result = Json.parseToJsonElement(receipt.content).jsonObject
            val token = result.getValue("undo_token").jsonPrimitive.content
            val row = audit.query()
            assertFalse(listOf("fixture-title", "fixture-note", token).any { it in row })
            val item = Json.parseToJsonElement(row).jsonArray.single().jsonObject
            assertEquals("APPLIED", item.getValue("result").jsonPrimitive.content.uppercase(java.util.Locale.ROOT))
            assertEquals("false", item.getValue("undo_available").jsonPrimitive.content)
            val metadata = Json.parseToJsonElement(item.getValue("args").jsonPrimitive.content).jsonObject
            assertEquals(mapOf("todo_id" to result.getValue("todo_id")), metadata)
        } }
    }
}
