package dev.aiharness.device

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.graphics.pdf.PdfRenderer
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import dev.aiharness.feature.workspace.DocxTextExtractor
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Activity-free acceptance of the real file backends, with only synthetic fixture content. */
@RunWith(AndroidJUnit4::class)
class ManagedWorkspaceExportDeviceTest {
    private val watchdog = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "s7g-watchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    @Test fun exportsCanBeReadThenIndividuallyMovedAndRestored() {
        try {
            phase("test_method", TEST_WATCHDOG_MS) {
                check(Looper.myLooper() != Looper.getMainLooper())
                val target = phase("target_context") { InstrumentationRegistry.getInstrumentation().targetContext }
                val outgoing = phase("fixture_parent") {
                    File(target.cacheDir.canonicalFile, "outgoing").also { dir ->
                        // Use the app's existing FileProvider route, not its real workspace.
                        try {
                            Files.createDirectory(dir.toPath())
                        } catch (_: FileAlreadyExistsException) {
                            check(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) && dir.canonicalFile == dir)
                        }
                    }
                }
                val scratch = phase("fixture_create") {
                    Files.createTempDirectory(outgoing.toPath(), "s7g-fixture-").toFile()
                }
                try {
                    val sandbox = phase("fixture_context") { FixtureContext(target, scratch) }
                    val db = phase("room_build") { Room.inMemoryDatabaseBuilder(sandbox, AiHarnessDatabase::class.java).build() }
                    try {
                        val audit = ToolAuditStore(sandbox)
                        try {
                            operation("audit_open") {
                                val expected = scratch.resolve("databases/tool-audit.db")
                                assertEquals(expected, sandbox.getDatabasePath("tool-audit.db"))
                                assertEquals(expected.path, audit.writableDatabase.path)
                            }
                            exercise(target, scratch, sandbox, db, audit)
                        } finally {
                            phase("audit_close") { audit.close() }
                        }
                    } finally {
                        phase("room_close") { db.close() }
                    }
                } finally {
                    phase("fixture_cleanup") { deleteFixture(scratch.toPath()) }
                }
            }
        } finally {
            watchdog.shutdown()
        }
    }

    private fun exercise(target: Context, scratch: File, sandbox: Context, db: AiHarnessDatabase, audit: ToolAuditStore) {
        val store = RoomWorkspaceStore(db)
        val exporter = DocumentExportTools(sandbox, store)
        val storage = StorageManagement(sandbox, AppStorageUsage(sandbox), ApkProjectWorkspace(sandbox, CapabilityBroker(sandbox)), audit)
        val root = scratch.resolve("agent-files")
        val preexisting = root.resolve("exports/managed/preexisting.pdf")
        val imported = root.resolve("imported/sample.docx")
        val unrelated = mapOf(preexisting to "unregistered PDF".encodeToByteArray(), imported to "synthetic import".encodeToByteArray())
        operation("fixture_seed") {
            for ((file, bytes) in unrelated) {
                check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
                file.writeBytes(bytes)
            }
        }
        val body = "Only this synthetic paragraph."
        val doc = operation("room_write") { store.writeDoc("Synthetic report", "# Review\n\n$body") }
        fun export(stage: String, format: String): File = operation(stage) {
            val args = buildJsonObject { put("document", doc.id); put("format", format) }
            val result = exporter.definition.executor.execute(args.toString())
            assertFalse(result.content, result.isError)
            val exported = Json.parseToJsonElement(result.content).jsonObject
            val output = File(exported.getValue("path").jsonPrimitive.content)
            assertTrue(output.isAbsolute && output.isFile && output.canonicalFile == output)
            assertTrue(output.toPath().startsWith(root.toPath()))
            assertEquals(doc.id, exported.getValue("document").jsonPrimitive.content)
            assertEquals(format, exported.getValue("format").jsonPrimitive.content)
            assertEquals(output.length(), exported.getValue("bytes").jsonPrimitive.long)
            output
        }
        val pdf = export("export_pdf", "pdf")
        val docx = export("export_docx", "docx")
        val md = export("export_md", "md")
        val txt = export("export_txt", "txt")
        val originals = operation("preview_bytes") { listOf(pdf, docx, md, txt).associateWith { it.readBytes() } }
        val pdfBytes = originals.getValue(pdf)
        val docxBytes = originals.getValue(docx)
        operation("preview_text") {
            assertEquals(root.resolve("exports"), md.parentFile)
            assertEquals(md.parentFile, txt.parentFile)
            assertTrue(originals.getValue(md).decodeToString().contains(body))
            assertTrue(originals.getValue(txt).decodeToString().contains(body))
        }
        operation("preview_docx") { assertTrue(DocxTextExtractor.extract(docxBytes).contains(body)) }
        operation("preview_pdf") {
            PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
                assertTrue(renderer.pageCount > 0)
                renderer.openPage(0).use { assertTrue(it.width > 0 && it.height > 0) }
            }
        }
        operation("preview_provider") {
            for (file in listOf(pdf, docx)) {
                assertEquals(root.resolve("exports/managed"), file.parentFile)
                val uri = FileProvider.getUriForFile(target, "${target.packageName}.files", file)
                val bytes = checkNotNull(target.contentResolver.openInputStream(uri)).use { it.readBytes() }
                assertArrayEquals(originals.getValue(file), bytes)
            }
        }

        fun listed(stage: String) = operation(stage) { storage.workspaceExports().items.associateBy { it.path } }
        fun path(file: File) = file.relativeTo(root).invariantSeparatorsPath
        val initial = listed("exports_initial_list")
        assertEquals(setOf(path(pdf), path(docx)), initial.keys)
        val selected = initial.getValue(path(pdf))
        assertEquals(pdfBytes.size.toLong(), selected.bytes)
        operation("trash_initial_empty") {
            assertTrue(androidFileOperations(SafeFileSystem(root)).trashEntries(includeResumableUndo = true).isEmpty())
        }

        val token = operation("storage_move_pdf") {
            val moved = storage.trashWorkspaceExport(selected)
            assertFalse(moved.failed)
            checkNotNull(moved.undoToken)
        }
        // Reopen the real filesystem adapter to prove the token is in the shared durable catalog.
        // Exercise the FILES route's backend and model, not the app-wide host/DI graph.
        val restarted = phase("trash_reopen") { androidFileOperations(SafeFileSystem(root)) }
        val row = operation("trash_list") {
            val entry = restarted.trashEntries(includeResumableUndo = true).single()
            UnifiedTrash.Entry.Backup(entry).also {
                assertEquals(UnifiedTrash.Section.FILES, it.section)
                assertEquals(token, it.token)
                assertEquals(pdf.name, it.title)
            }
        }
        operation("trash_verify_pdf_move") {
            assertFalse(pdf.exists())
            assertArrayEquals(docxBytes, docx.readBytes())
        }
        assertEquals(setOf(path(docx)), listed("exports_after_move").keys)
        val trashFiles = phase("fixture_trash_adapter") { MeetingFiles(sandbox, db) }
        operation("trash_restore_pdf") {
            val restored = UnifiedTrash.Outcome.FileResult(trashFiles.restoreFileUndo(restarted, row.token))
            assertFalse(restored.result.content, restored.result.isError)
        }
        operation("trash_verify_pdf_restore") {
            assertArrayEquals(pdfBytes, pdf.readBytes())
            assertTrue(restarted.trashEntries(includeResumableUndo = true).isEmpty())
        }
        assertEquals(initial.keys, listed("exports_after_restore").keys)

        // The Settings adapter has a separate undo entry point; exercise it with the other format.
        val secondItem = listed("settings_list").getValue(path(docx))
        assertEquals(docxBytes.size.toLong(), secondItem.bytes)
        val secondToken = operation("settings_move_docx") {
            val moved = storage.trashWorkspaceExport(secondItem)
            assertFalse(moved.failed)
            assertFalse(docx.exists())
            assertArrayEquals(pdfBytes, pdf.readBytes())
            checkNotNull(moved.undoToken)
        }
        assertEquals(setOf(path(pdf)), listed("settings_after_move").keys)
        operation("settings_restore_docx") { assertTrue(storage.restoreWorkspaceExport(secondToken)) }
        operation("fixture_verify_bytes") {
            for ((file, bytes) in originals + unrelated) assertArrayEquals(file.name, bytes, file.readBytes())
            assertTrue(restarted.trashEntries(includeResumableUndo = true).isEmpty())
        }
        assertEquals(initial.keys, listed("exports_final_list").keys)
    }

    // Structured cancellation waits for blocking/NonCancellable I/O to exit. The watchdog is only
    // a diagnostic alarm: it never interrupts or detaches I/O and never races it with cleanup.
    private fun <T> operation(label: String, block: suspend () -> T): T = phase(label) {
        try {
            runBlocking { withTimeout(STAGE_TIMEOUT_MS) { withContext(Dispatchers.IO) { block() } } }
        } catch (timeout: TimeoutCancellationException) {
            throw AssertionError("Fixture operation timed out: $label", timeout)
        }
    }

    // For synchronous setup and teardown, the per-stage deadline only emits a diagnostic.
    private fun <T> phase(label: String, timeoutMs: Long = STAGE_TIMEOUT_MS, block: () -> T): T {
        val start = SystemClock.elapsedRealtime()
        stageLog(label, "begin", "test", start)
        val alarm = watchdog.schedule({ stageLog(label, "timeout", "watchdog", start) }, timeoutMs, TimeUnit.MILLISECONDS)
        return try {
            block().also { stageLog(label, "end", "test", start) }
        } catch (failure: Throwable) {
            stageLog(label, "failed", "test", start)
            throw failure
        } finally {
            alarm.cancel(false)
        }
    }

    private fun stageLog(label: String, event: String, thread: String, start: Long) {
        val now = SystemClock.elapsedRealtime()
        Log.i("AIH-S7G-TEST", "$label $event thread=$thread t_ms=$now elapsed_ms=${now - start}")
    }

    // Delete only the unique temp directory; walkFileTree does not follow symlinks by default.
    private fun deleteFixture(scratch: Path) {
        Files.walkFileTree(scratch, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, failure: IOException?): FileVisitResult {
                if (failure != null) throw failure
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private class FixtureContext(target: Context, private val scratch: File) : ContextWrapper(target) {
        private fun child(parent: File, name: String): File {
            require(name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name)
            return File(parent, name).also { check(it.parentFile == parent && it.canonicalFile == it) }
        }
        private fun directory(name: String) = child(scratch, name).apply {
            check(mkdir() || Files.isDirectory(toPath(), NOFOLLOW_LINKS))
        }

        override fun getApplicationContext(): Context = this
        override fun getDataDir() = scratch
        override fun getFilesDir() = scratch
        override fun getCacheDir() = directory("cache")
        override fun getCodeCacheDir() = directory("code-cache")
        override fun getNoBackupFilesDir() = directory("no-backup")
        override fun getDir(name: String, mode: Int) = directory("app_$name")
        override fun getExternalFilesDir(type: String?): File? = null
        override fun getExternalCacheDir(): File? = null
        override fun getDatabasePath(name: String) = child(directory("databases"), name)
        override fun databaseList(): Array<String> = directory("databases").list() ?: emptyArray()
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?) = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)
        override fun deleteDatabase(name: String) = SQLiteDatabase.deleteDatabase(getDatabasePath(name))
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            check(name == "apk-project-workspace") { "Unexpected fixture preferences" }
            return EmptyFixturePreferences
        }
        override fun deleteSharedPreferences(name: String): Boolean = error("Unexpected fixture preferences deletion")
        override fun moveSharedPreferencesFrom(sourceContext: Context, name: String): Boolean = error("Unexpected fixture preferences move")
        override fun moveDatabaseFrom(sourceContext: Context, name: String): Boolean = error("Unexpected fixture database move")
        override fun createDeviceProtectedStorageContext(): Context = error("Unexpected fixture context escape")
    }

    // The project adapter requests its preferences at construction; no project operation should edit them.
    private object EmptyFixturePreferences : SharedPreferences {
        override fun getAll(): Map<String, *> = emptyMap<String, Any>()
        override fun getString(key: String?, defValue: String?) = defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = defValue
        override fun getLong(key: String?, defValue: Long) = defValue
        override fun getFloat(key: String?, defValue: Float) = defValue
        override fun getBoolean(key: String?, defValue: Boolean) = defValue
        override fun contains(key: String?) = false
        override fun edit(): SharedPreferences.Editor = error("Unexpected fixture preferences edit")
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private companion object {
        const val STAGE_TIMEOUT_MS = 12_000L
        const val TEST_WATCHDOG_MS = 75_000L
    }
}
