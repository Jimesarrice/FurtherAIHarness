package dev.aiharness.agent

import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*
import kotlinx.serialization.json.*

class FileOperationsTest {
    @get:Rule val temp=TemporaryFolder()
    private fun args(vararg pairs:Pair<String,String>)=buildJsonObject{pairs.forEach{put(it.first,it.second)}}.toString()
    private fun fixtureOperations(
        fs: SafeFileSystem,
        beforeQuickCommit: (File) -> Unit = {},
        beforeRestorePublish: (File) -> Unit = {},
        managedIdentity: (File) -> String? = ::fixtureIdentity,
        beforeManagedPublish: (File) -> Unit = {},
        namespace: FileNamespace = JvmFileNamespace,
        afterManagedMove: (File) -> Unit = {},
        beforeManagedPurge: (File) -> Unit = {},
        afterManagedPurge: (File) -> Unit = {},
        clock: () -> Long = System::nanoTime,
    ) = FileOperations(fs, beforeQuickCommit, beforeRestorePublish, managedIdentity, beforeManagedPublish,
        namespace, afterManagedMove, beforeManagedPurge, afterManagedPurge, clock)

    private fun moveFixture(action: (File, File) -> FileNamespace.Outcome) = object : FileNamespace by JvmFileNamespace {
        override fun move(source: FileNamespace.Parent, name: String, stamp: String,
            target: FileNamespace.Parent, newName: String) = action(source.entry(name), target.entry(newName))
    }

    private fun legacyPublication(ledger: File, file: File) {
        val previous = Json.parseToJsonElement(ledger.readText()).jsonObject
        ledger.writeText(JsonObject(previous - setOf("installed_v2", "publish_move_v2") +
            ("version" to JsonPrimitive(TrashTree.capture(file, hashContents = false).fingerprint)) +
            ("stage_inode" to JsonPrimitive(fixtureIdentity(file)!!))).toString())
    }

    @Test fun `confirmed trash deletion checks content and membership before touching backups`()=runTest {
        val root=temp.newFolder("confirmed-trash").canonicalFile
        val ops=fixtureOperations(SafeFileSystem(root))
        suspend fun trash(name:String):String {
            File(root,name).writeText("old!")
            return ops.definitions.first{it.name=="file_delete"}.executor.execute(args("path" to name)).content.substringAfter("undo_token=")
        }
        val first=trash("first.txt")
        val backup=File(root,".tool-state/trash/$first")
        val cancelled=ops.previewTrash(first)
        assertEquals(listOf(first),cancelled.entries.map{it.token})
        assertEquals("old!",backup.readText()) // A preview, including a dismissed one, never purges.
        val partition=ops.previewTrash()
        val time=backup.lastModified()
        backup.writeText("new!");backup.setLastModified(time)
        assertFailsWith<IllegalArgumentException>{ops.purgeConfirmedTrash(cancelled)}
        assertFailsWith<IllegalArgumentException>{ops.purgeConfirmedTrash(partition)}
        val beforeAdding=ops.previewTrash()
        val second=trash("second.txt")
        assertFailsWith<IllegalArgumentException>{ops.purgeConfirmedTrash(beforeAdding)}
        assertEquals(setOf(first,second),ops.trashEntries().map{it.token}.toSet())
        File(root,"first.txt").writeText("live replacement")
        assertFalse(ops.purgeConfirmedTrash(ops.previewTrash(first)).isError)
        assertEquals("live replacement",File(root,"first.txt").readText())
        assertFalse(ops.restoreToken(second).isError)
    }

    @Test fun `confirmed directory backup deletes only reviewed manifest paths`()=runTest {
        val root=temp.newFolder("confirmed-dir").canonicalFile
        val ops=fixtureOperations(SafeFileSystem(root))
        val directory=File(root,"meeting-fixture").apply{mkdir()}
        File(directory,"caption.txt").writeText("fixture only")
        File(directory,"empty").mkdir()
        val token=ops.movePreparedDirectoryToTrash(directory.path)
        val preview=ops.previewTrash(token)
        assertEquals(1,preview.entries.size)
        assertFalse(ops.purgeConfirmedTrash(preview).isError)
        assertFalse(directory.exists())
        assertTrue(ops.trashEntries().isEmpty())
    }

    @Test fun `pending directory survives every purge route until explicitly published`() = runTest {
        val root = temp.newFolder("pending-commit").canonicalFile
        val fs = SafeFileSystem(root)
        val ops = fixtureOperations(fs)
        val original = File(root, "managed").apply { mkdir() }
        File(original, "fixture.txt").writeText("preserve")
        val token = ops.movePreparedDirectoryToTrash(original.path, pendingCommit = true)
        val restarted = fixtureOperations(fs)
        val backup = assertNotNull(restarted.directoryUndo(token))
        assertEquals(FileOperations.UndoPhase.PENDING_DELETE, backup.phase)
        assertTrue(restarted.trashEntries().isEmpty())
        assertFalse(restarted.trashEmptyFingerprint().contains(token))
        assertFails { restarted.previewTrash(token) }
        assertFails { restarted.purgeTrash(token, immediate = true) }
        assertFails { restarted.purgeTrash(token, now = Long.MAX_VALUE) }
        assertFails { restarted.emptyTrash(listOf(token)) }
        assertFalse(restarted.emptyTrash(emptyList()).isError)
        assertContains(restarted.purgeExpiredTrash(Long.MAX_VALUE), "purged=0")
        assertFails { restarted.restoreToken(token) }
        assertFails { restarted.installUndoDirectory(token) {} }
        assertEquals("preserve", File(backup.backup, "fixture.txt").readText())
        assertFalse(original.exists())
        restarted.transitionDirectoryUndo(token, FileOperations.UndoPhase.PENDING_DELETE, FileOperations.UndoPhase.COMMITTED)
        assertEquals(token, restarted.trashEntries().single().token)
        assertContains(restarted.purgeExpiredTrash(Long.MAX_VALUE), "purged=1")
    }

    @Test fun `confirmed rollback and interrupted restore keep their exact token and backup`() {
        val root = temp.newFolder("undo-checkpoints").canonicalFile
        val fs = SafeFileSystem(root)
        val ops = fixtureOperations(fs)
        val original = File(root, "managed").apply { mkdir() }
        File(original, "fixture.txt").writeText("original bytes")
        val token = ops.movePreparedDirectoryToTrash(original.path, pendingCommit = true)
        val phase = FileOperations.UndoPhase.ROLLING_BACK
        ops.transitionDirectoryUndo(token, FileOperations.UndoPhase.PENDING_DELETE, phase)
        // A failed installation must not consume the protected backup or overwrite the live conflict.
        original.mkdir()
        File(original, "fixture.txt").writeText("different bytes")
        assertFails { ops.installUndoDirectory(token) {} }
        assertEquals("different bytes", File(original, "fixture.txt").readText())
        assertTrue(original.deleteRecursively())
        val restarted = fixtureOperations(fs)
        assertEquals(phase, assertNotNull(restarted.directoryUndo(token)).phase)
        restarted.installUndoDirectory(token) {}
        restarted.validateInstalledUndoDirectory(token)
        assertEquals("original bytes", File(original, "fixture.txt").readText())
        assertFails { restarted.finishDirectoryUndo(token) }
        assertTrue(assertNotNull(restarted.directoryUndo(token)).backup.isDirectory)
        restarted.transitionDirectoryUndo(token, phase, FileOperations.UndoPhase.RESTORED)
        restarted.finishDirectoryUndo(token)
        assertFails { restarted.directoryUndo(token) }
    }

    @Test fun `interrupted commit is neither purgeable nor eligible for automatic replay`() {
        val root = temp.newFolder("restore-commit").canonicalFile
        val fs = SafeFileSystem(root)
        val ops = fixtureOperations(fs)
        val original = File(root, "managed").apply { mkdir() }
        File(original, "fixture.txt").writeText("original bytes")
        val token = ops.movePreparedDirectoryToTrash(original.path, pendingCommit = true)
        val phase = FileOperations.UndoPhase.COMMITTED
        ops.transitionDirectoryUndo(token, FileOperations.UndoPhase.PENDING_DELETE, phase)
        ops.transitionDirectoryUndo(token, phase, FileOperations.UndoPhase.RESTORING)
        assertFalse(ops.trashEntries(includeResumableUndo = true).single().canPurge)
        assertTrue(ops.trashEntries().isEmpty())
        ops.transitionDirectoryUndo(token, FileOperations.UndoPhase.RESTORING, FileOperations.UndoPhase.COMMITTING_RESTORE)
        val restarted = fixtureOperations(fs)
        assertTrue(restarted.trashEntries(includeResumableUndo = true).isEmpty())
        assertFails { restarted.installUndoDirectory(token) {} }
        assertFails { restarted.finishDirectoryUndo(token) }
        assertContains(restarted.purgeExpiredTrash(Long.MAX_VALUE), "purged=0")
        assertEquals("original bytes", File(assertNotNull(restarted.directoryUndo(token)).backup, "fixture.txt").readText())
    }

    @Test fun `marked tree retains type and purge fence after an incomplete delete`() {
        val root = temp.newFolder("purge-remainder").canonicalFile
        val originalType = "project.json"
        val marker = ".aih-purging-apk"
        File(root, originalType).writeText("{}")
        val selected = File(root, "source.txt").apply { writeText("synthetic source") }
        val tree = TrashTree.capture(root)
        val unreviewed = File(root, "late.txt").apply { writeText("late fixture") }
        assertFails { tree.markForDeletion(marker, originalType).delete(listOf(originalType, marker)) }
        assertFalse(selected.exists())
        assertTrue(File(root, marker).isFile && File(root, originalType).isFile)
        assertEquals("late fixture", unreviewed.readText())
        TrashTree.capture(root).markForDeletion(marker, originalType).delete(listOf(originalType, marker))
        assertFalse(root.exists())
    }

    @Test fun `expired single and partition confirmations keep data and require a fresh snapshot`() = runTest {
        val root = temp.newFolder("expired-confirmation").canonicalFile
        var latest = 42L
        var reads = 0
        var finalCheckExpires = false
        val ops = fixtureOperations(SafeFileSystem(root)) {
            if (finalCheckExpires && ++reads == 2) latest + TrashConfirmation.VALID_FOR_NANOS else latest
        }
        fun add(name: String): String {
            val source = File(root, name).apply { mkdir() }
            File(source, "data").writeText(name)
            return ops.movePreparedDirectoryToTrash(source.path)
        }
        val first = add("first")
        val second = add("second")
        val single = ops.previewTrash(first)
        val partition = ops.previewTrash()
        latest += TrashConfirmation.VALID_FOR_NANOS
        assertContains(assertFails { ops.purgeConfirmedTrash(single) }.message.orEmpty(), "预览已过期")
        assertContains(assertFails { ops.purgeConfirmedTrash(partition) }.message.orEmpty(), "预览已过期")
        assertEquals(setOf(first, second), ops.trashEntries().map { it.token }.toSet())
        val freshSingle = ops.previewTrash(first)
        finalCheckExpires = true // Expire during final fingerprint validation while already under the lock.
        assertFails { ops.purgeConfirmedTrash(freshSingle) }
        finalCheckExpires = false
        assertFalse(ops.purgeConfirmedTrash(ops.previewTrash(first)).isError)
        assertFalse(ops.purgeConfirmedTrash(ops.previewTrash()).isError)
        assertTrue(ops.trashEntries().isEmpty())
    }

    @Test fun `reject traversal and live revoked grant`() {
        val workspace=temp.newFolder("workspace");val shared=temp.newFolder("shared");var grant=true
        val fs=SafeFileSystem(workspace,{if(grant)listOf(shared) else emptyList()})
        assertFailsWith<IllegalArgumentException>{fs.resolve("../shared/a")}
        assertEquals(File(shared,"a").canonicalFile,fs.resolve(File(shared,"a").path))
        grant=false;assertFailsWith<IllegalArgumentException>{fs.resolve(File(shared,"a").path)}
    }
    @Test fun `write overwrite undo and changed target conflict`()=runTest {
        val root=temp.newFolder("files");val ops=fixtureOperations(SafeFileSystem(root))
        suspend fun call(name:String,a:String)=ops.definitions.first{it.name==name}.executor.execute(a)
        val first=call("file_write",args("path" to "a.txt","content" to "first"));assertFalse(first.isError)
        val blocked=call("file_write",args("path" to "a.txt","content" to "second"));assertTrue(blocked.isError);assertEquals("first",File(root,"a.txt").readText())
        val second=call("file_write","""{"path":"a.txt","content":"second","overwrite":true}""");assertFalse(second.isError)
        val token=second.content.substringAfter("undo_token=")
        assertFalse(call("audit_undo",args("undo_token" to token)).isError);assertEquals("first",File(root,"a.txt").readText())
        File(root,"a.txt").writeText("user change")
        assertTrue(call("audit_undo",args("undo_token" to first.content.substringAfter("undo_token="))).isError)
        assertEquals("user change",File(root,"a.txt").readText())
    }
    // Windows NIO does not expose fileKey. Use the fixture's creation stamp only to model
    // an identity-capable provider here; production declines a path with an unavailable key.
    private fun fixtureIdentity(file: File): String? = StorageFiles.attributes(file.toPath()).let {
        it.fileKey()?.toString() ?: it.creationTime().toString()
    }

    @Test fun `managed export needs a verified identity and a vacant destination`() {
        val blockedRoot = temp.newFolder().canonicalFile
        val unsupported = fixtureOperations(SafeFileSystem(blockedRoot), managedIdentity = { null }, clock = System::nanoTime)
        assertFailsWith<IllegalStateException> { unsupported.publishDocumentExport("Review", "pdf", byteArrayOf(1)) }
        assertTrue(unsupported.workspaceDeletePage().items.isEmpty())
        assertTrue(File(blockedRoot, "exports/managed").listFiles()!!.isEmpty())

        val root = temp.newFolder().canonicalFile
        val ops = fixtureOperations(SafeFileSystem(root), managedIdentity = ::fixtureIdentity,
            beforeManagedPublish = { it.writeText("already here") }, clock = System::nanoTime)
        assertFailsWith<java.nio.file.FileAlreadyExistsException> {
            ops.publishDocumentExport("Review", "docx", "completed synthetic bytes".toByteArray())
        }
        assertEquals("already here", File(root, "exports/managed").listFiles()!!.single().readText())
        assertTrue(File(root, ".tool-state/managed-stage").listFiles()!!.isEmpty())
        assertTrue(ops.workspaceDeletePage().items.isEmpty())
        assertFailsWith<IllegalArgumentException> { ops.publishDocumentExport("Review", "md", byteArrayOf(1)) }
        assertFailsWith<IllegalArgumentException> { ops.publishDocumentExport("Review", "pdf", byteArrayOf()) }
    }

    @Test fun `only published exports qualify and cancelling a selection has no effects`() = runTest {
        val root = temp.newFolder().canonicalFile
        val fs = SafeFileSystem(root)
        val ops = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
        val ordinary = listOf("review.txt", "imported/incoming.txt", "exports/report.pdf", "office/out.docx",
            "exports/managed/unregistered.pdf", ".tool-state/quick-published/unregistered.txt").map {
            File(root, it).apply { parentFile.mkdirs(); writeText("uncoordinated") }
        }
        assertTrue(ops.workspaceDeletePage().items.isEmpty())
        val picked = ops.publishDocumentExport("Review", "pdf", "synthetic bytes".toByteArray())
        val selected = ops.workspaceDeletePage().items.single()
        assertEquals("exports/managed/${picked.name}", selected.path)
        assertEquals(picked.length(), selected.bytes)
        assertEquals("synthetic bytes", fs.resolve(selected.path).readText())
        assertTrue(ops.trashEntries().isEmpty())
        val copy = ops.definitions.single { it.name == "file_copy" }.executor.execute(args("path" to selected.path,
            "destination" to "exports/editable.pdf"))
        assertFalse(copy.isError, copy.content)
        assertEquals("synthetic bytes", File(root, "exports/editable.pdf").readText())
        assertTrue(ordinary.all { it.readText() == "uncoordinated" })

        val result = ops.trashWorkspaceItem(selected)
        assertFalse(result.isError, result.content)
        assertFalse(picked.exists())
        val restarted = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
        val token = result.content.substringAfter("undo_token=")
        assertEquals(token, restarted.trashEntries().single().token)
        assertTrue(restarted.workspaceDeletePage().items.isEmpty())
        assertFalse(restarted.restoreToken(token).isError)
        assertEquals("synthetic bytes", picked.readText())
        assertEquals(selected.path, restarted.workspaceDeletePage().items.single().path)
        assertTrue(restarted.trashEntries().isEmpty())
        val next = restarted.trashWorkspaceItem(restarted.workspaceDeletePage().items.single()).content.substringAfter("undo_token=")
        assertNotEquals(token, next)
        assertFalse(restarted.purgeTrash(next, immediate = true).isError)
        assertTrue(restarted.workspaceDeletePage().items.isEmpty())
        assertTrue(File(root, ".tool-state/managed-exports").listFiles()!!.isEmpty())
    }

    @Test fun `publication recovery abandons only its own unpublished stage or finishes a verified move`() {
        for (moved in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val fs = SafeFileSystem(root)
            var expected: File? = null
            val stop: (File) -> Unit = { file -> expected = file; throw java.io.IOException("synthetic interruption") }
            val interrupted = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime,
                beforeManagedPublish = if (moved) ({}) else stop, afterManagedMove = if (moved) stop else ({}))
            assertFailsWith<java.io.IOException> { interrupted.publishDocumentExport("Crash", "pdf", "synthetic bytes".toByteArray()) }
            val file = checkNotNull(expected)
            assertEquals(moved, file.exists())
            val stage = File(root, ".tool-state/managed-stage")
            val ledger = File(root, ".tool-state/managed-exports")
            assertEquals(if (moved) 1 else 2, stage.listFiles()!!.size)
            val unknown = File(stage, "unregistered.part").apply { writeText("unrelated synthetic bytes") }
            val restarted = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
            val page = restarted.workspaceDeletePage()
            assertEquals(listOf(unknown.name), stage.list()!!.toList())
            assertEquals(if (moved) 1 else 0, page.items.size)
            if (moved) {
                assertEquals("synthetic bytes", file.readText())
                assertFalse(restarted.trashWorkspaceItem(page.items.single()).isError)
                assertFalse(restarted.purgeConfirmedTrash(restarted.previewTrash()).isError)
                assertFalse(file.exists())
            }
            assertTrue(ledger.listFiles()!!.isEmpty())
            assertTrue(restarted.workspaceDeletePage().items.isEmpty())
            assertTrue(restarted.trashEntries(includeResumableUndo = true).isEmpty())
            assertEquals("unrelated synthetic bytes", unknown.readText())
            assertEquals(listOf(unknown.name), stage.list()!!.toList())
        }
    }

    @Test fun `interruption after the durable move receipt is visible and requires confirmed disposal before another export`() {
        val root = temp.newFolder().canonicalFile
        val fs = SafeFileSystem(root)
        val ledger = File(root, ".tool-state/managed-exports")
        val stages = File(root, ".tool-state/managed-stage")
        var output: File? = null
        val interrupted = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime,
            namespace = moveFixture { stage, target ->
                assertContains(ledger.listFiles()!!.single().readText(), "MOVING")
                assertFalse(target.exists())
                assertContentEquals(byteArrayOf(42), stage.readBytes())
                output = target
                FileNamespace.Outcome.UNCERTAIN
            })
        assertFailsWith<java.io.IOException> { interrupted.publishDocumentExport("Crash", "pdf", byteArrayOf(42)) }
        val restarted = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
        val page = restarted.workspaceDeletePage()
        assertTrue(page.items.isEmpty())
        val pending = page.pendingExports.single()
        assertEquals(1L, pending.bytes)
        repeat(3) {
            assertContains(assertFailsWith<IllegalStateException> {
                restarted.publishDocumentExport("Again", "pdf", byteArrayOf(43))
            }.message.orEmpty(), "存储空间管理")
            assertEquals(2, stages.listFiles()!!.size)
            assertEquals(1, ledger.listFiles()!!.size)
        }
        val concurrent = checkNotNull(output).apply { writeText("independent file at destination") }
        restarted.discardPendingWorkspaceExport(pending)
        assertEquals("independent file at destination", concurrent.readText())
        assertTrue(stages.listFiles()!!.isEmpty())
        assertTrue(ledger.listFiles()!!.isEmpty())
        assertTrue(restarted.workspaceDeletePage().pendingExports.isEmpty())
        assertContentEquals(byteArrayOf(43), restarted.publishDocumentExport("Again", "pdf", byteArrayOf(43)).readBytes())
    }

    @Test fun `known unsupported no-replace moves never accumulate complete stages on repeated failure`() {
        val root = temp.newFolder().canonicalFile
        val fs = SafeFileSystem(root)
        repeat(3) {
            val ops = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime,
                namespace = moveFixture { _, _ -> FileNamespace.Outcome.NOT_MOVED })
            assertFailsWith<UnsupportedOperationException> { ops.publishDocumentExport("Unsupported", "docx", byteArrayOf(7)) }
            assertTrue(File(root, ".tool-state/managed-stage").listFiles()!!.isEmpty())
            assertTrue(File(root, ".tool-state/managed-exports").listFiles()!!.isEmpty())
            assertTrue(File(root, "exports/managed").listFiles()!!.isEmpty())
            assertTrue(ops.workspaceDeletePage().pendingExports.isEmpty())
        }
    }

    @Test fun `pending disposal refuses a consumed candidate or a changed recovery copy`() {
        for (changed in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val fs = SafeFileSystem(root)
            val ops = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime,
                namespace = moveFixture { _, _ -> FileNamespace.Outcome.UNCERTAIN })
            assertFailsWith<java.io.IOException> { ops.publishDocumentExport("Crash", "pdf", byteArrayOf(9)) }
            val pending = ops.workspaceDeletePage().pendingExports.single()
            val stage = File(root, ".tool-state/managed-stage").listFiles()!!.single { it.extension == "part" }
            if (changed) {
                stage.writeText("changed synthetic contents")
                assertFailsWith<IllegalStateException> { ops.discardPendingWorkspaceExport(pending) }
                assertEquals("changed synthetic contents", stage.readText())
                assertTrue(ops.workspaceDeletePage().pendingExports.isEmpty())
            } else {
                val output = File(root, pending.path)
                val candidate = stage.parentFile.listFiles()!!.single { it.extension == "candidate" }
                java.nio.file.Files.move(candidate.toPath(), output.toPath())
                assertFailsWith<IllegalStateException> { ops.discardPendingWorkspaceExport(pending) }
                assertTrue(stage.exists())
                val restarted = fixtureOperations(fs)
                val item = restarted.workspaceDeletePage().items.single()
                assertTrue(restarted.workspaceDeletePage().pendingExports.isEmpty())
                val moved = restarted.trashWorkspaceItem(item)
                assertFalse(moved.isError, moved.content)
                assertFailsWith<IllegalStateException> { restarted.discardPendingWorkspaceExport(pending) }
                assertFalse(restarted.restoreWorkspaceItem(moved.content.substringAfter("undo_token=")).isError)
                assertContentEquals(byteArrayOf(9), output.readBytes())
            }
        }
    }

    @Test fun `published but unverifiable files do not authorize staging cleanup`() {
        val root = temp.newFolder().canonicalFile
        val fs = SafeFileSystem(root)
        var expected: File? = null
        val ops = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime,
            afterManagedMove = { expected = it; throw java.io.IOException("synthetic interruption") })
        assertFailsWith<java.io.IOException> { ops.publishDocumentExport("Crash", "docx", byteArrayOf(7)) }
        val output = checkNotNull(expected)
        assertTrue(output.delete())
        val stage = File(root, ".tool-state/managed-stage").listFiles()!!.single { it.extension == "part" }
        val restarted = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
        assertTrue(restarted.workspaceDeletePage().items.isEmpty())
        assertContentEquals(byteArrayOf(7), stage.readBytes()) // No final name does not prove it never existed.
        output.writeText("different synthetic file")
        assertTrue(restarted.workspaceDeletePage().items.isEmpty())
        assertContentEquals(byteArrayOf(7), stage.readBytes())
        assertEquals("different synthetic file", output.readText())
    }

    @Test fun `partition purge verifies a surviving staging link against the committed backup`() {
        val root = temp.newFolder().canonicalFile
        val fs = SafeFileSystem(root)
        val ops = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
        val output = ops.publishDocumentExport("Trash", "pdf", byteArrayOf(1, 2, 3))
        val moved = ops.trashWorkspaceItem(ops.workspaceDeletePage().items.single())
        assertFalse(moved.isError, moved.content)
        val token = moved.content.substringAfter("undo_token=")
        val backup = File(root, ".tool-state/trash/$token")
        val ledger = File(root, ".tool-state/managed-exports").listFiles()!!.single()
        // Model a surviving staging name for the exact recorded inode, with no visible export left.
        val stage = File(root, ".tool-state/managed-stage/${ledger.nameWithoutExtension}.part")
        java.nio.file.Files.createLink(stage.toPath(), backup.toPath())
        legacyPublication(ledger, backup)
        assertFalse(output.exists())
        val restarted = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
        assertFalse(restarted.purgeConfirmedTrash(restarted.previewTrash()).isError)
        assertFalse(stage.exists())
        assertFalse(backup.exists())
        assertFalse(ledger.exists())
    }

    @Test fun `managed purge resumes before or after unlink without restoring its token`() {
        for (removed in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val fs = SafeFileSystem(root)
            val stop: (File) -> Unit = { throw java.io.IOException("synthetic interruption") }
            val ops = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime,
                beforeManagedPurge = if (removed) ({}) else stop, afterManagedPurge = if (removed) stop else ({}))
            val original = ops.publishDocumentExport("Purge", "docx", "synthetic export".toByteArray())
            val token = ops.trashWorkspaceItem(ops.workspaceDeletePage().items.single()).content.substringAfter("undo_token=")
            val preview = ops.previewTrash(token)
            assertFailsWith<java.io.IOException> { ops.purgeConfirmedTrash(preview) }
            val backup = File(root, ".tool-state/trash/$token")
            val journal = File(root, ".tool-state/undo/$token.json")
            assertTrue(journal.readText().contains("CONFIRMED"))
            assertEquals(!removed, backup.exists())
            original.writeText("new file at the original name")
            val restarted = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
            assertFailsWith<IllegalArgumentException> { restarted.restoreWorkspaceItem(token) }
            assertTrue(restarted.trashEntries(includeResumableUndo = true).isEmpty())
            assertTrue(restarted.trashEntries().isEmpty())
            assertFalse(journal.exists())
            assertFalse(backup.exists())
            assertEquals("new file at the original name", original.readText())
            assertTrue(restarted.workspaceDeletePage().items.isEmpty())
        }
    }

    @Test fun `partition purge journals all managed choices and a changed pending backup cannot block new choices`() = runTest {
        val root = temp.newFolder().canonicalFile
        val fs = SafeFileSystem(root)
        val ops = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime,
            afterManagedPurge = { throw java.io.IOException("synthetic interruption after unlink") })
        repeat(2) { ops.publishDocumentExport("Purge $it", "pdf", "fixture $it".toByteArray()) }
        val tokens = ops.workspaceDeletePage().items.map { ops.trashWorkspaceItem(it).content.substringAfter("undo_token=") }
        val failed = ops.purgeConfirmedTrash(ops.previewTrash())
        assertTrue(failed.isError)
        assertTrue(tokens.all { File(root, ".tool-state/undo/$it.json").readText().contains("CONFIRMED") })
        val replacement = File(root, ".tool-state/trash/${tokens.first()}").apply { writeText("unrelated replacement") }
        val restarted = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
        assertFailsWith<IllegalArgumentException> { restarted.restoreToken(tokens.first()) }
        File(root, "ordinary.txt").writeText("ordinary backup")
        val ordinary = restarted.definitions.single { it.name == "file_delete" }.executor.execute(args("path" to "ordinary.txt"))
        assertFalse(ordinary.isError, ordinary.content)
        val ordinaryToken = ordinary.content.substringAfter("undo_token=")
        assertEquals(listOf(ordinaryToken), restarted.trashEntries(includeResumableUndo = true).map { it.token })
        assertFalse(restarted.purgeConfirmedTrash(restarted.previewTrash()).isError)
        assertEquals("unrelated replacement", replacement.readText())
        assertTrue(File(root, ".tool-state/undo/${tokens.first()}.json").isFile)
        assertFalse(File(root, ".tool-state/undo/${tokens.last()}.json").exists())
        assertTrue(restarted.trashEntries(includeResumableUndo = true).isEmpty())
    }

    @Test fun `missing ordinary payload is not treated as a completed purge`() = runTest {
        val root = temp.newFolder().canonicalFile
        val ops = fixtureOperations(SafeFileSystem(root))
        File(root, "ordinary.txt").writeText("ordinary backup")
        val deleted = ops.definitions.single { it.name == "file_delete" }.executor.execute(args("path" to "ordinary.txt"))
        val token = deleted.content.substringAfter("undo_token=")
        assertTrue(File(root, ".tool-state/trash/$token").delete())
        assertFailsWith<java.nio.file.NoSuchFileException> { ops.purgeTrash(token, immediate = true) }
        assertTrue(File(root, ".tool-state/undo/$token.json").isFile)
    }

    @Test fun `keyset pages continue past invalid windows and revalidate live state`() {
        val root = temp.newFolder().canonicalFile
        val fs = SafeFileSystem(root)
        val ops = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
        repeat(3) { ops.publishDocumentExport("Page $it", "pdf", byteArrayOf((it + 1).toByte())) }
        val ledger = File(root, ".tool-state/managed-exports")
        // Create records below all the generated IDs, crossing an entirely empty candidate page.
        repeat(ManagedDocumentExports.PAGE_SIZE * 2) { index ->
            val suffix = index.toString(16).padStart(12, '0')
            File(ledger, "00000000-0000-0000-0000-$suffix.json").writeText("invalid synthetic record")
        }
        val first = ops.workspaceDeletePage()
        val second = ops.workspaceDeletePage(checkNotNull(first.nextCursor))
        assertTrue(first.items.isEmpty() && second.items.isEmpty())
        val cursor = checkNotNull(second.nextCursor)
        val seen = ops.workspaceDeletePage(cursor)
        assertEquals(3, seen.items.size)
        assertNull(seen.nextCursor)
        val selected = seen.items.first()
        val moved = ops.trashWorkspaceItem(selected)
        assertFalse(moved.isError, moved.content)
        val refreshed = ops.workspaceDeletePage(cursor)
        assertEquals(seen.items.drop(1).map { it.path }, refreshed.items.map { it.path })
        assertFailsWith<IllegalStateException> { ops.trashWorkspaceItem(selected) }
        assertFalse(ops.restoreWorkspaceItem(moved.content.substringAfter("undo_token=")).isError)
        assertEquals(seen.items.map { it.path }, ops.workspaceDeletePage(cursor).items.map { it.path })
    }

    @Test fun `confirmed managed export must still match its recorded bytes`() {
        val root = temp.newFolder().canonicalFile
        val ops = fixtureOperations(SafeFileSystem(root), managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
        val picked = ops.publishDocumentExport("Review", "docx", "first".toByteArray())
        val selected = ops.workspaceDeletePage().items.single()
        val time = java.nio.file.Files.getLastModifiedTime(picked.toPath())
        picked.writeText("other")
        java.nio.file.Files.setLastModifiedTime(picked.toPath(), time)
        assertFailsWith<IllegalStateException> { ops.trashWorkspaceItem(selected) }
        assertTrue(ops.trashEntries(includeResumableUndo = true).isEmpty())
        assertEquals("other", picked.readText())
    }

    @Test fun `general mutations do not touch managed exports or their ancestor`() = runTest {
        val root = temp.newFolder().canonicalFile
        val fs = SafeFileSystem(root)
        val ops = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
        val output = ops.publishDocumentExport("Review", "pdf", "synthetic export".toByteArray())
        val path = ops.workspaceDeletePage().items.single().path
        val ordinaryPath = "exports/ordinary.txt"
        val actions = listOf("file_write" to args("path" to path, "content" to "change"),
            "file_write_range" to args("path" to path, "content" to "change"),
            "file_rename" to args("path" to path, "name" to "renamed.pdf"),
            "file_delete" to args("path" to "exports"),
            "file_move" to args("path" to "exports", "destination" to "moved"),
            "file_mkdir" to args("path" to "exports/managed/nested"))
        for ((name, input) in actions) assertTrue(ops.definitions.single { it.name == name }.executor.execute(input).isError, name)
        assertFailsWith<IllegalArgumentException> { ops.overwriteBytes(output.path, byteArrayOf(3)) }
        val androidWriter = AndroidFileTools(root).definitions.single { it.name == "file_write" }.executor
        assertTrue(androidWriter.execute(args("path" to path, "content" to "change")).isError)
        assertFalse(androidWriter.execute(args("path" to ordinaryPath, "content" to "sibling")).isError)
        assertEquals("sibling", File(root, ordinaryPath).readText())
        assertEquals("synthetic export", output.readText())
        assertTrue(ops.trashEntries().isEmpty())
    }

    @Test fun `quick commit failure rolls back or preserves only its own verified backup`() {
        for (conflict in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val unrelated = File(root, ".tool-state/quick-delete-unbound/unknown").apply {
                parentFile.mkdirs(); writeText("leave this")
            }
            val fs = SafeFileSystem(root)
            val ops = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, beforeQuickCommit = { detached ->
                if (conflict) detached.writeText("synthetic conflict")
                throw java.io.IOException("synthetic commit failure")
            }, clock = System::nanoTime)
            val picked = ops.publishDocumentExport("Review", "pdf", "synthetic original".toByteArray())
            val result = ops.trashWorkspaceItem(ops.workspaceDeletePage().items.single())
            assertTrue(result.isError)
            val restarted = fixtureOperations(fs, managedIdentity = ::fixtureIdentity, clock = System::nanoTime)
            assertTrue(restarted.trashEntries().isEmpty())
            if (conflict) {
                val token = result.content.lineSequence().single { it.startsWith("undo_token=") }.substringAfter('=')
                val backup = File(root, ".tool-state/trash/$token")
                val entry = restarted.trashEntries(includeResumableUndo = true).single()
                assertEquals(token, entry.token)
                assertFalse(entry.canPurge)
                assertFailsWith<IllegalArgumentException> { restarted.purgeTrash(token, immediate = true) }
                assertFalse(restarted.emptyTrash(emptyList()).isError)
                assertFailsWith<IllegalArgumentException> { restarted.restoreToken(token) }
                assertEquals("synthetic conflict", picked.readText())
                assertEquals("synthetic original", backup.readText())
                assertTrue(picked.delete())
                assertFalse(restarted.restoreToken(token).isError)
                assertFalse(backup.exists())
            } else assertFalse(result.content.contains("undo_token="))
            assertEquals("synthetic original", picked.readText())
            assertEquals("leave this", unrelated.readText())
            assertTrue(restarted.trashEntries(includeResumableUndo = true).isEmpty())
        }
    }

    @Test fun `deleted restore publishes neither a partial copy nor over a live conflict`() = runTest {
        for (directory in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val fs = SafeFileSystem(root)
            val original = File(root, "restore-fixture")
            if (directory) original.mkdir()
            val payload = if (directory) File(original, "body.txt") else original
            payload.writeText("original bytes")
            val normal = fixtureOperations(fs)
            val deleted = normal.definitions.first { it.name == "file_delete" }.executor.execute(args("path" to original.name))
            assertFalse(deleted.isError, deleted.content)
            val token = deleted.content.substringAfter("undo_token=")
            val backup = File(root, ".tool-state/trash/$token")
            val interrupted = fixtureOperations(fs, beforeRestorePublish = { staged ->
                if (directory) File(staged, "body.txt").writeText("partial") else staged.writeText("partial")
                throw java.io.IOException("synthetic interruption")
            }, clock = System::nanoTime)
            assertFailsWith<java.io.IOException> { interrupted.restoreToken(token) }
            assertFalse(original.exists())
            assertEquals("original bytes", (if (directory) File(backup, "body.txt") else backup).readText())
            val blocked = fixtureOperations(fs, beforeRestorePublish = {
                if (directory) original.mkdir() else original.writeText("replacement")
            }, clock = System::nanoTime)
            assertFailsWith<IllegalArgumentException> { blocked.restoreToken(token) }
            if (directory) assertTrue(original.listFiles()!!.isEmpty()) else assertEquals("replacement", original.readText())
            assertTrue(original.delete())
            assertFalse(normal.restoreToken(token).isError)
            assertEquals("original bytes", payload.readText())
            assertFalse(backup.exists())
            assertFailsWith<IllegalArgumentException> { normal.restoreToken(token) }
        }
    }

    @Test fun `trash survives tool recreation and restores`()=runTest {
        val root=temp.newFolder("trash");File(root,"a.txt").writeText("keep")
        val ops=fixtureOperations(SafeFileSystem(root))
        val result=ops.definitions.first{it.name=="file_delete"}.executor.execute(args("path" to "a.txt"))
        assertFalse(result.isError);assertFalse(File(root,"a.txt").exists())
        val restart=fixtureOperations(SafeFileSystem(root))
        val restored=restart.definitions.first{it.name=="file_restore"}.executor.execute(args("undo_token" to result.content.substringAfter("undo_token=")))
        assertFalse(restored.isError,restored.content);assertEquals("keep",File(root,"a.txt").readText())
    }
    @Test fun `prepared undo reports only the exact deleted directory on success`() {
        val root=temp.newFolder("prepared-undo").canonicalFile
        val directory=File(root,"meeting").apply{mkdir()}
        val token=java.util.UUID.randomUUID().toString()
        val ops=fixtureOperations(SafeFileSystem(root))
        File(directory,"fixture.txt").writeText("synthetic")
        assertEquals(token,ops.movePreparedDirectoryToTrash(directory.path,token))
        val restored=mutableListOf<File>()
        assertFalse(ops.restoreToken(token){restored+=it}.isError)
        assertEquals(listOf(directory),restored)
        assertEquals("synthetic",File(directory,"fixture.txt").readText())
        assertFailsWith<IllegalArgumentException>{ops.restoreToken(token){restored+=it}}
        assertEquals(listOf(directory),restored)
    }
    @Test fun `delete and restore accept noncanonical workspace alias`()=runTest {
        val actual=temp.newFolder("alias-target");val link=File(temp.root,"alias-link")
        try{java.nio.file.Files.createSymbolicLink(link.toPath(),actual.toPath())}catch(e:Exception){org.junit.Assume.assumeNoException("symbolic links unavailable",e)}
        val ops=fixtureOperations(SafeFileSystem(link));File(actual,"folder").mkdir();File(actual,"folder/中文.txt").writeText("preserve bytes")
        val result=ops.definitions.first{it.name=="file_delete"}.executor.execute(args("path" to File(link,"folder").path));assertFalse(result.isError,result.content)
        val token=result.content.substringAfter("undo_token=");assertFalse(File(actual,"folder").exists())
        val restored=fixtureOperations(SafeFileSystem(link)).restoreToken(token);assertFalse(restored.isError,restored.content);assertEquals("preserve bytes",File(actual,"folder/中文.txt").readText())
    }
    @Test fun `trash respects thirty day minimum retention`()=runTest {
        val root=temp.newFolder("retention");File(root,"a.txt").writeText("keep")
        val ops=fixtureOperations(SafeFileSystem(root));suspend fun call(name:String,a:String)=ops.definitions.first{it.name==name}.executor.execute(a)
        val deleted=call("file_delete",args("path" to "a.txt"));val token=deleted.content.substringAfter("undo_token=")
        assertTrue(call("trash_list","{}").content.contains(token));assertTrue(call("trash_purge",args("undo_token" to token)).isError)
        val record=File(root,".tool-state/undo/$token.json");val old=Json.parseToJsonElement(record.readText()).jsonObject
        record.writeText(JsonObject(old+mapOf("created_at" to JsonPrimitive(System.currentTimeMillis()-31L*24*60*60*1000))).toString())
        assertFalse(call("trash_purge",args("undo_token" to token)).isError);assertTrue(call("file_restore",args("undo_token" to token)).isError)
    }
    @Test fun `automatic cleanup only purges expired trash backups`()=runTest {
        val root=temp.newFolder("auto-retention");val ops=fixtureOperations(SafeFileSystem(root))
        File(root,"old.txt").writeText("old");File(root,"recent.txt").writeText("recent")
        suspend fun trash(path:String)=ops.definitions.first{it.name=="file_delete"}.executor.execute(args("path" to path)).content.substringAfter("undo_token=")
        val oldToken=trash("old.txt");val recent=trash("recent.txt")
        val record=File(root,".tool-state/undo/$oldToken.json");val old=Json.parseToJsonElement(record.readText()).jsonObject
        record.writeText(JsonObject(old+mapOf("created_at" to JsonPrimitive(System.currentTimeMillis()-31L*24*60*60*1000))).toString())
        assertTrue(ops.purgeExpiredTrash().contains("purged=1"));assertFalse(record.exists())
        assertTrue(File(root,".tool-state/undo/$recent.json").exists());assertFalse(ops.restoreToken(recent).isError)
        assertEquals("recent",File(root,"recent.txt").readText())
    }
    @Test fun `immediate purge is explicit and consumes only the selected token`()=runTest {
        val root=temp.newFolder("immediate");val ops=fixtureOperations(SafeFileSystem(root))
        File(root,"first.txt").writeText("first");File(root,"other.txt").writeText("other")
        suspend fun call(name:String,a:String)=ops.definitions.first{it.name==name}.executor.execute(a)
        val token=call("file_delete",args("path" to "first.txt")).content.substringAfter("undo_token=")
        val other=call("file_delete",args("path" to "other.txt")).content.substringAfter("undo_token=")
        assertEquals(5L,ops.trashEntries().first{it.token==token}.bytes)
        assertTrue(call("trash_purge",args("undo_token" to token)).isError)
        assertTrue(call("trash_purge_now",args("undo_token" to token)).isError)
        assertTrue(ops.trashSummary(token).contains("first.txt"));assertTrue(ops.trashFingerprint(token).isNotBlank())
        val result=call("trash_purge_now",buildJsonObject{put("undo_token",token);put("confirm_permanent",true)}.toString())
        assertFalse(result.isError,result.content);assertTrue(result.content.contains("backup_bytes=5"))
        assertFalse(File(root,".tool-state/trash/$token").exists());assertTrue(call("file_restore",args("undo_token" to token)).isError)
        assertFalse(ops.restoreToken(other).isError);assertEquals("other",File(root,"other.txt").readText())
    }
    @Test fun `purge rejects a forged backup path and nontrash tokens`()=runTest {
        val root=temp.newFolder("forged");val ops=fixtureOperations(SafeFileSystem(root));File(root,"keep.txt").writeText("keep")
        suspend fun call(name:String,a:String)=ops.definitions.first{it.name==name}.executor.execute(a)
        val token=call("file_delete",args("path" to "keep.txt")).content.substringAfter("undo_token=")
        val record=File(root,".tool-state/undo/$token.json");val original=record.readText();val r=Json.parseToJsonElement(original).jsonObject
        val target=File(root,"unrelated.txt").apply{writeText("untouched")}
        record.writeText(JsonObject(r+mapOf("other" to JsonPrimitive(target.path))).toString())
        assertTrue(call("trash_purge_now",buildJsonObject{put("undo_token",token);put("confirm_permanent",true)}.toString()).isError)
        assertEquals("untouched",target.readText());record.writeText(original);assertFalse(ops.restoreToken(token).isError)
        val created=call("file_write",args("path" to "created.txt","content" to "preserve")).content.substringAfter("undo_token=")
        assertTrue(call("trash_purge_now",buildJsonObject{put("undo_token",created);put("confirm_permanent",true)}.toString()).isError)
        assertEquals("preserve",File(root,"created.txt").readText())
    }
    @Test fun `empty trash rejects stale preview then clears all selected backups only`()=runTest {
        val root=temp.newFolder("empty-trash");val ops=fixtureOperations(SafeFileSystem(root))
        suspend fun call(name:String,a:String)=ops.definitions.first{it.name==name}.executor.execute(a)
        suspend fun trash(name:String):String {File(root,name).writeText(name);return call("file_delete",args("path" to name)).content.substringAfter("undo_token=")}
        val first=trash("first.txt");val stale=ops.trashEmptyFingerprint();val second=trash("second.txt")
        File(root,"first.txt").writeText("new file at original path")
        val created=call("file_write",args("path" to "keep.txt","content" to "preserve")).content.substringAfter("undo_token=")
        assertNotEquals(stale,ops.trashEmptyFingerprint())
        assertTrue(call("trash_empty","""{"expected_tokens":["$first"],"confirm_permanent":true}""").isError)
        assertEquals(2,ops.trashEntries().size)
        assertTrue(call("trash_empty","""{"expected_tokens":["$first","$second"]}""").isError)
        val result=call("trash_empty","""{"expected_tokens":["$first","$second"],"confirm_permanent":true}""")
        assertFalse(result.isError,result.content);assertTrue(result.content.contains("purged=2"));assertTrue(ops.trashEntries().isEmpty())
        assertEquals("new file at original path",File(root,"first.txt").readText());assertEquals("preserve",File(root,"keep.txt").readText())
        assertTrue(File(root,".tool-state/undo/$created.json").isFile)
        assertTrue(call("file_restore",args("undo_token" to first)).isError)
        assertFalse(call("trash_empty","""{"expected_tokens":[],"confirm_permanent":true}""").isError)
    }
    @Test fun `overwriteBytes keeps a backup and undoes only while unchanged`()=runTest {
        val root=temp.newFolder("overwrite-bytes");val ops=fixtureOperations(SafeFileSystem(root));val f=File(root,"a.bin");f.writeBytes(byteArrayOf(1,2,3))
        val token=ops.overwriteBytes("a.bin",byteArrayOf(9,9))
        assertContentEquals(byteArrayOf(9,9),f.readBytes());assertFalse(ops.restoreToken(token).isError);assertContentEquals(byteArrayOf(1,2,3),f.readBytes())
        val second=ops.overwriteBytes("a.bin",byteArrayOf(7));f.writeBytes(byteArrayOf(5))
        assertFailsWith<IllegalArgumentException>{ops.restoreToken(second)};assertContentEquals(byteArrayOf(5),f.readBytes())
        assertFailsWith<IllegalArgumentException>{ops.overwriteBytes("missing.bin",byteArrayOf(1))}
    }
    @Test fun `read is bounded and byte offsets work`()=runTest {
        val root=temp.newFolder("read");File(root,"a.txt").writeBytes(ByteArray(600000){'a'.code.toByte()})
        val ops=fixtureOperations(SafeFileSystem(root));val tool=ops.definitions.first{it.name=="file_read"}
        val result=tool.executor.execute(args("path" to "a.txt"));assertFalse(result.isError);assertTrue(result.content.contains("next_offset=524288"));assertTrue(result.content.length<525000)
        val range=tool.executor.execute("""{"path":"a.txt","offset":599998,"length":2}""");assertTrue(range.content.endsWith("aa"));assertTrue(range.content.contains("eof=true"))
    }
}
