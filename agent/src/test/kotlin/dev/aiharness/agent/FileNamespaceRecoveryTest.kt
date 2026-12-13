package dev.aiharness.agent

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class FileNamespaceRecoveryTest {
    @Rule @JvmField val temp = TemporaryFolder()

    private class Faults : FileNamespace by JvmFileNamespace {
        var beforeMove: (File, File) -> Unit = { _, _ -> }
        var afterMove: (FileNamespace.Outcome) -> FileNamespace.Outcome = { it }
        var onSync: (File) -> Unit = {}
        var moves = 0
        override fun move(source: FileNamespace.Parent, name: String, stamp: String,
            target: FileNamespace.Parent, newName: String): FileNamespace.Outcome {
            beforeMove(source.entry(name), target.entry(newName))
            moves++
            return afterMove(JvmFileNamespace.move(source, name, stamp, target, newName))
        }
        override fun sync(parent: FileNamespace.Parent) {
            JvmFileNamespace.sync(parent)
            onSync(parent.directory)
        }
    }

    private fun ops(root: File, namespace: FileNamespace = JvmFileNamespace) = FileOperations(
        SafeFileSystem(root), managedIdentity = JvmFileNamespace::identity, namespace = namespace, clock = System::nanoTime)

    private suspend fun deleteResult(ops: FileOperations, file: File) =
        ops.definitions.single { it.name == "file_delete" }.executor.execute(
            buildJsonObject { put("path", file.path) }.toString())

    private suspend fun delete(ops: FileOperations, file: File): String {
        val result = deleteResult(ops, file)
        assertFalse(result.isError, result.content)
        return result.content.substringAfter("undo_token=")
    }

    @Test fun `late conflict in move keeps regular file and directory targets untouched`() {
        for (directory in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val faults = Faults()
            var target: File? = null
            faults.beforeMove = { candidate, name ->
                assertContentEquals(byteArrayOf(4, 2), candidate.readBytes())
                assertFalse(name.exists())
                if (directory) assertTrue(name.mkdir()) else name.writeText("concurrent")
                target = name
            }
            val interrupted = ops(root, faults)
            assertFailsWith<FileAlreadyExistsException> { interrupted.publishDocumentExport("raced", "pdf", byteArrayOf(4, 2)) }
            val occupied = checkNotNull(target)
            if (directory) assertTrue(occupied.isDirectory) else assertEquals("concurrent", occupied.readText())
            assertTrue(ops(root).workspaceDeletePage().items.isEmpty())
            assertTrue(File(root, ".tool-state/managed-stage").listFiles()!!.isEmpty())
        }
    }

    @Test fun `publication keeps independent recovery until both directory and record commits sync`() {
        for (onLedger in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val faults = Faults()
            val ledger = File(root, ".tool-state/managed-exports")
            val parent = File(root, "exports/managed")
            faults.onSync = { dir ->
                if (faults.moves > 0 && (if (onLedger) dir == ledger &&
                        ledger.listFiles().orEmpty().any { it.readText().contains("PUBLISHED") } else dir == parent)) {
                    throw IOException("synthetic failed directory sync")
                }
            }
            assertFailsWith<IOException> { ops(root, faults).publishDocumentExport("sync", "pdf", byteArrayOf(3, 2, 1)) }
            val recovery = File(root, ".tool-state/managed-stage").listFiles()!!.single()
            val dest = parent.listFiles()!!.single()
            assertContentEquals(dest.readBytes(), recovery.readBytes())
            assertFalse(Files.isSameFile(recovery.toPath(), dest.toPath()))
            assertEquals(1, ops(root).workspaceDeletePage().items.size)
            assertFalse(recovery.exists())
        }
    }

    @Test fun `ambiguous quick move remains unpurgeable and can be restored after restart`() {
        val root = temp.newFolder().canonicalFile
        val faults = Faults()
        val operations = ops(root, faults)
        val output = operations.publishDocumentExport("quick", "docx", byteArrayOf(5, 7))
        faults.afterMove = { outcome ->
            assertEquals(FileNamespace.Outcome.MOVED, outcome)
            FileNamespace.Outcome.UNCERTAIN
        }
        val result = operations.trashWorkspaceItem(operations.workspaceDeletePage().items.single())
        assertTrue(result.isError)
        val token = result.content.substringAfter("undo_token=")
        val restarted = ops(root)
        assertFalse(output.exists())
        assertFalse(restarted.trashEntries(includeResumableUndo = true).single().canPurge)
        assertFailsWith<IllegalArgumentException> { restarted.purgeTrash(token, immediate = true) }
        assertFalse(restarted.restoreToken(token).isError)
        assertContentEquals(byteArrayOf(5, 7), output.readBytes())
    }

    @Test fun `regular restore resumes an installed inode after either sync failure without moving again`() = runTest {
        for (commit in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val target = File(root, "restore.txt").apply { writeText("complete") }
            val token = delete(ops(root), target)
            val journal = File(root, ".tool-state/undo/$token.json")
            val backup = File(root, ".tool-state/trash/$token")
            val faults = Faults()
            faults.onSync = { dir ->
                if (faults.moves == 1 && (if (commit) dir == journal.parentFile && journal.readText().contains("RESTORED") else dir == root)) {
                    throw IOException("synthetic failed restore sync")
                }
            }
            assertFailsWith<IOException> { ops(root, faults).restoreToken(token) }
            assertEquals("complete", target.readText())
            assertEquals("complete", backup.readText())
            assertFalse(ops(root).trashEntries(includeResumableUndo = true).single().canPurge)
            assertFailsWith<IllegalArgumentException> { ops(root).purgeTrash(token, immediate = true) }
            faults.onSync = {}
            assertFalse(ops(root, faults).restoreToken(token).isError)
            assertEquals(1, faults.moves)
            assertEquals("complete", target.readText())
            assertFalse(backup.exists())
            assertFalse(journal.exists())
        }
    }

    @Test fun `regular restore cannot adopt identical bytes from another inode after ambiguous move`() = runTest {
        val root = temp.newFolder().canonicalFile
        val target = File(root, "restore.txt").apply { writeText("same bytes") }
        val token = delete(ops(root), target)
        val separate = File(root, "replacement").apply { writeText("same bytes") }
        val backup = File(root, ".tool-state/trash/$token")
        val displaced = File(root, "displaced")
        val faults = Faults().apply {
            afterMove = { outcome ->
                assertEquals(FileNamespace.Outcome.MOVED, outcome)
                Files.move(target.toPath(), displaced.toPath()) // keep inode allocated to rule out reuse
                Files.move(separate.toPath(), target.toPath())
                FileNamespace.Outcome.UNCERTAIN
            }
        }
        assertFailsWith<IllegalStateException> { ops(root, faults).restoreToken(token) }
        assertFailsWith<IllegalStateException> { ops(root).restoreToken(token) }
        assertEquals("same bytes", target.readText())
        assertEquals("same bytes", backup.readText())
        assertFalse(ops(root).trashEntries(includeResumableUndo = true).single().canPurge)
    }

    @Test fun `missing public symbol refuses new regular deletion and preserves old backup for retry`() = runTest {
        val root = temp.newFolder().canonicalFile
        val operations = FileOperations(SafeFileSystem(root))
        val original = File(root, "blocked.txt").apply { writeText("keep") }
        val blocked = deleteResult(operations, original)
        assertTrue(blocked.isError)
        assertContains(blocked.content, "FILE_NAMESPACE_UNAVAILABLE")
        assertFalse(blocked.content.contains("undo_token="))
        assertFalse(File(root, ".tool-state").exists())
        assertEquals("keep", original.readText())
        val token = delete(ops(root), original)
        assertFailsWith<UnsupportedOperationException> { operations.restoreToken(token) }
        assertFailsWith<UnsupportedOperationException> { operations.publishDocumentExport("off device", "pdf", byteArrayOf(1)) }
        assertFalse(original.exists())
        assertEquals("keep", File(root, ".tool-state/trash/$token").readText())
        assertFalse(ops(root).restoreToken(token).isError)
        assertEquals("keep", original.readText())
    }

    @Test fun `unproved protected staging refuses delete and restore without touching source or old backup`() = runTest {
        for (differentMount in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val destination = File(root, "submount").apply { mkdir() }
            val old = File(destination, "old.txt").apply { writeText("old data") }
            val token = delete(ops(root), old)
            val backup = File(root, ".tool-state/trash/$token")
            val undo = File(root, ".tool-state/undo/$token.json")
            val initialUndo = undo.readBytes()
            val staging = File(root, ".tool-state/regular-restore")
            val source = File(destination, "current.txt").apply { writeText("source data") }
            val stamp = JvmFileNamespace.evidence(JvmFileNamespace.bind(destination), source.name)
            val backupStamp = JvmFileNamespace.evidence(JvmFileNamespace.bind(backup.parentFile), backup.name)
            val blocked = object : FileNamespace by JvmFileNamespace {
                override fun sameMount(first: FileNamespace.Parent, second: FileNamespace.Parent): Boolean {
                    assertTrue(JvmFileNamespace.sameMount(first, second))
                    // A separate target mount, or unavailable mount IDs (both yield false).
                    return differentMount && (first.directory == destination) == (second.directory == destination)
                }
                override fun move(source: FileNamespace.Parent, name: String, stamp: String,
                    target: FileNamespace.Parent, newName: String): FileNamespace.Outcome = error("must not try to move")
            }
            val result = deleteResult(ops(root, blocked), source)
            assertTrue(result.isError)
            assertContains(result.content, "FILE_NAMESPACE_RESTORE_UNAVAILABLE")
            assertFalse(result.content.contains("undo_token="))
            assertContains(assertFailsWith<IllegalArgumentException> { ops(root, blocked).restoreToken(token) }.message!!,
                "FILE_NAMESPACE_RESTORE_UNAVAILABLE")
            assertTrue(JvmFileNamespace.matches(JvmFileNamespace.bind(destination), source.name, stamp))
            assertTrue(JvmFileNamespace.matches(JvmFileNamespace.bind(backup.parentFile), backup.name, backupStamp))
            assertContentEquals(initialUndo, undo.readBytes())
            assertContentEquals(arrayOf(token), backup.parentFile.list())
            assertContentEquals(arrayOf("$token.json"), undo.parentFile.list())
            assertTrue(staging.listFiles()!!.isEmpty())
            assertFalse(old.exists())
            assertFalse(ops(root).restoreToken(token).isError)
            assertEquals("old data", old.readText())
        }
    }

    @Test fun `old flat RESTORING receipt migrates exact NOT_MOVED candidate from another mount`() = runTest {
        val root = temp.newFolder().canonicalFile
        val toDir = File(root, "active").apply { mkdir() }
        val target = File(toDir, "restore.txt").apply { writeText("exact backup") }
        val token = delete(ops(root), target)
        val log = File(root, ".tool-state/undo/$token.json")
        val backup = File(root, ".tool-state/trash/$token")
        val from = JvmFileNamespace.bind(backup.parentFile)
        val to = JvmFileNamespace.bind(toDir)
        val flat = backup.copyTo(from.entry("$token.restore-part"))
        log.writeText(JsonObject(Json.parseToJsonElement(log.readText()).jsonObject + mapOf(
            "directory_undo_phase" to JsonPrimitive("RESTORING"),
            "regular_restore_v2" to buildJsonObject {
                put("from", from.id); put("to", to.id); put("candidate", flat.name)
                put("payload", JvmFileNamespace.evidence(from, flat.name).encode())
                put("backup", JvmFileNamespace.evidence(from, backup.name).encode())
            }
        )).toString())
        var moves = 0
        val separate = object : FileNamespace by JvmFileNamespace {
            override fun sameMount(first: FileNamespace.Parent, second: FileNamespace.Parent): Boolean =
                (first == from) == (second == from) && JvmFileNamespace.sameMount(first, second)
            override fun move(source: FileNamespace.Parent, name: String, stamp: String,
                target: FileNamespace.Parent, newName: String): FileNamespace.Outcome {
                moves++
                if (!sameMount(source, target)) return FileNamespace.Outcome.NOT_MOVED
                assertEquals(to, target)
                assertEquals("payload", name)
                assertEquals(File(root, ".tool-state/regular-restore"), source.directory.parentFile)
                assertEquals(source.directory.name, UUID.fromString(source.directory.name).toString())
                return JvmFileNamespace.move(source, name, stamp, target, newName)
            }
        }
        val oldReceipt = log.readBytes()
        assertEquals(FileNamespace.Outcome.NOT_MOVED,
            separate.move(from, flat.name, JvmFileNamespace.stamp(from, flat.name), to, target.name))
        assertContentEquals(oldReceipt, log.readBytes())
        assertEquals("exact backup", backup.readText())
        assertEquals("exact backup", flat.readText())
        assertFalse(target.exists())
        assertFalse(ops(root, separate).restoreToken(token).isError)
        assertEquals(2, moves) // One simulated old attempt and one protected-stage publish.
        assertEquals("exact backup", target.readText())
        assertFalse(log.exists() || flat.exists() || backup.exists())
    }

    @Test fun `regular RESTORED is not a directory undo and retains backup on absent or replaced target`() = runTest {
        for (replace in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val target = File(root, "restore.txt").apply { writeText("keep exact inode") }
            val token = delete(ops(root), target)
            val log = File(root, ".tool-state/undo/$token.json")
            val backup = File(root, ".tool-state/trash/$token")
            val faults = Faults().apply { onSync = { dir ->
                if (dir == log.parentFile && log.readText().contains("RESTORED")) throw IOException("after receipt replacement")
            } }
            assertFailsWith<IOException> { ops(root, faults).restoreToken(token) }
            assertEquals("RESTORED", Json.parseToJsonElement(log.readText()).jsonObject.str("directory_undo_phase"))
            val saved = log.readBytes()
            val displaced = File(root, "displaced")
            Files.move(target.toPath(), displaced.toPath())
            if (replace) target.writeText(displaced.readText())
            val operation = ops(root)
            assertNull(operation.directoryUndo(token))
            assertFailsWith<IllegalStateException> { operation.finishDirectoryUndo(token) }
            // Agent-level counterpart of the Android shared undo dispatch, not an Android entry point test.
            assertFailsWith<IllegalStateException> {
                operation.directoryUndo(token)?.let { operation.finishDirectoryUndo(token) } ?: operation.restoreToken(token)
            }
            assertContentEquals(saved, log.readBytes())
            assertEquals("keep exact inode", backup.readText())
            assertFalse(operation.trashEntries(includeResumableUndo = true).single().canPurge)
            if (replace) {
                assertEquals(displaced.readText(), target.readText())
                assertFalse(Files.isSameFile(displaced.toPath(), target.toPath()))
                Files.delete(target.toPath())
            } else assertFalse(target.exists())
            Files.move(displaced.toPath(), target.toPath())
            assertFalse(operation.restoreToken(token).isError)
            assertFalse(backup.exists() || log.exists())
        }
    }

    @Test fun `NOT_MOVED after candidate disappearance retains the MOVING receipt and sole copy`() {
        val root = temp.newFolder().canonicalFile
        val faults = Faults().apply { beforeMove = { candidate, _ -> Files.delete(candidate.toPath()) } }
        assertFailsWith<UnsupportedOperationException> { ops(root, faults).publishDocumentExport("lost", "pdf", byteArrayOf(6)) }
        val stage = File(root, ".tool-state/managed-stage").listFiles()!!.single()
        val ledger = File(root, ".tool-state/managed-exports").listFiles()!!.single()
        val restarted = ops(root)
        assertContains(ledger.readText(), "MOVING")
        assertContentEquals(byteArrayOf(6), stage.readBytes())
        assertFailsWith<IllegalStateException> { restarted.discardPendingWorkspaceExport(restarted.workspaceDeletePage().pendingExports.single()) }
        assertTrue(stage.exists() && ledger.exists())
    }

    @Test fun `legacy LINKING cannot clean its stage until the exact survivor directory is synced`() {
        val root = temp.newFolder().canonicalFile
        val live = ops(root).publishDocumentExport("legacy", "pdf", byteArrayOf(4, 1))
        val ledger = File(root, ".tool-state/managed-exports").listFiles()!!.single()
        val stage = File(root, ".tool-state/managed-stage/${ledger.nameWithoutExtension}.part")
        Files.createLink(stage.toPath(), live.toPath())
        val previous = Json.parseToJsonElement(ledger.readText()).jsonObject
        ledger.writeText(JsonObject(previous - setOf("installed_v2", "publish_move_v2") + mapOf(
            "phase" to JsonPrimitive("LINKING"),
            "version" to JsonPrimitive(TrashTree.capture(live, hashContents = false).fingerprint),
            "stage_inode" to JsonPrimitive(JvmFileNamespace.identity(live)),
        )).toString())
        val faults = Faults().apply { onSync = { if (it == live.parentFile) throw IOException("live directory sync denied") } }
        assertTrue(ops(root, faults).workspaceDeletePage().items.isEmpty())
        assertContains(ledger.readText(), "LINKING")
        assertContentEquals(byteArrayOf(4, 1), stage.readBytes())
        assertEquals(1, ops(root).workspaceDeletePage().items.size)
        assertFalse(stage.exists())
    }

    @Test fun `PUBLISHED sync that replaces the live parent preserves independent recovery on replay`() {
        val root = temp.newFolder().canonicalFile
        val managedDir = File(root, "exports/managed")
        val detached = File(root, "detached-live")
        val ledgerDir = File(root, ".tool-state/managed-exports")
        val faults = Faults()
        var replaced = false
        faults.onSync = { dir ->
            if (!replaced && dir == ledgerDir && dir.listFiles().orEmpty().any { it.readText().contains("PUBLISHED") }) {
                val name = managedDir.list()!!.single()
                Files.move(managedDir.toPath(), detached.toPath())
                assertTrue(managedDir.mkdir())
                File(managedDir, name).writeBytes(byteArrayOf(6, 1)) // Same payload, unrelated parent and inode.
                replaced = true
            }
        }
        assertFailsWith<IllegalStateException> { ops(root, faults).publishDocumentExport("changed", "pdf", byteArrayOf(6, 1)) }
        assertTrue(replaced)
        val backup = File(root, ".tool-state/managed-stage").listFiles()!!.single()
        assertContains(ledgerDir.listFiles()!!.single().readText(), "PUBLISHED")
        assertTrue(ops(root).workspaceDeletePage().items.isEmpty())
        assertContentEquals(byteArrayOf(6, 1), backup.readBytes())
        Files.move(managedDir.toPath(), File(root, "unrelated-live").toPath())
        Files.move(detached.toPath(), managedDir.toPath())
        assertEquals(1, ops(root).workspaceDeletePage().items.size)
        assertFalse(backup.exists())
    }

    @Test fun `interrupted managed purge cannot prove absence under a replacement trash parent`() {
        for (oldUnbound in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val faults = Faults()
            val operation = ops(root, faults)
            operation.publishDocumentExport("purge", "pdf", byteArrayOf(2, 1))
            val token = operation.trashWorkspaceItem(operation.workspaceDeletePage().items.single()).content.substringAfter("undo_token=")
            val journal = File(root, ".tool-state/undo/$token.json")
            val trash = File(root, ".tool-state/trash")
            val payload = File(trash, token)
            val detached = File(root, "detached-trash")
            val ledger = File(root, ".tool-state/managed-exports").listFiles()!!.single()
            // Exercise NEW legacy QUICK_TREE confirmation too: its record must capture the exact parent.
            journal.writeText(JsonObject(Json.parseToJsonElement(journal.readText()).jsonObject - "quick_move_v2" +
                ("quick_inode_fingerprint" to JsonPrimitive(TrashTree.capture(payload).fingerprint))).toString())
            faults.onSync = { dir ->
                if (dir == journal.parentFile && journal.readText().contains("CONFIRMED")) throw IOException("interrupted confirmation")
            }
            assertFailsWith<IOException> { operation.purgeConfirmedTrash(operation.previewTrash(token)) }
            val confirmed = Json.parseToJsonElement(journal.readText()).jsonObject
            assertEquals(JvmFileNamespace.bind(trash).id, confirmed.str("managed_purge_parent"))
            if (oldUnbound) journal.writeText(JsonObject(confirmed - "managed_purge_parent").toString())
            Files.move(trash.toPath(), detached.toPath())
            assertTrue(trash.mkdir())
            assertTrue(ops(root).trashEntries(includeResumableUndo = true).isEmpty())
            assertContentEquals(byteArrayOf(2, 1), File(detached, token).readBytes())
            assertTrue(ledger.exists() && journal.exists())
            Files.move(trash.toPath(), File(root, "unrelated-trash").toPath())
            Files.move(detached.toPath(), trash.toPath())
            assertTrue(ops(root).trashEntries().isEmpty())
            assertFalse(ledger.exists() || journal.exists() || payload.exists())
        }
    }

    @Test fun `published replay must sync an already unlinked stage before exposing the live export`() {
        val root = temp.newFolder().canonicalFile
        val stage = File(root, ".tool-state/managed-stage")
        val ledger = File(root, ".tool-state/managed-exports")
        val faults = Faults().apply { onSync = { dir ->
            if (dir == stage && dir.listFiles()!!.isEmpty() && ledger.listFiles().orEmpty().any { "PUBLISHED" in it.readText() }) {
                throw IOException("stage unlink not yet durable")
            }
        } }
        assertFailsWith<IOException> { ops(root, faults).publishDocumentExport("unlink", "pdf", byteArrayOf(5)) }
        assertTrue(stage.listFiles()!!.isEmpty())
        assertContains(ledger.listFiles()!!.single().readText(), "PUBLISHED")
        assertTrue(ops(root, faults).workspaceDeletePage().items.isEmpty())
        val live = File(root, "exports/managed").listFiles()!!.single()
        assertContentEquals(byteArrayOf(5), live.readBytes())
        faults.onSync = {}
        assertEquals(1, ops(root, faults).workspaceDeletePage().items.size)
    }

    @Test fun `confirmed purge retains the backup until stage unlink is durable in legacy and v2`() {
        for (legacy in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val faults = Faults()
            val operation = ops(root, faults)
            // Preserve the exact v2 recovery inode to simulate recovery after an unsynced unlink.
            val retained = File(root, "retained-stage")
            val stageDir = File(root, ".tool-state/managed-stage")
            val ledgerDir = File(root, ".tool-state/managed-exports")
            faults.onSync = { dir ->
                if (!legacy && dir == stageDir && !retained.exists()) {
                    dir.listFiles()!!.singleOrNull { it.extension == "part" }?.let {
                        Files.createLink(retained.toPath(), it.toPath())
                    }
                }
            }
            val live = operation.publishDocumentExport("stage", "pdf", byteArrayOf(2, 7))
            val ledger = ledgerDir.listFiles()!!.single()
            val stage = File(stageDir, "${ledger.nameWithoutExtension}.part")
            val token = operation.trashWorkspaceItem(operation.workspaceDeletePage().items.single()).content.substringAfter("undo_token=")
            val journal = File(root, ".tool-state/undo/$token.json")
            val backup = File(root, ".tool-state/trash/$token")
            assertFalse(live.exists())
            if (legacy) {
                Files.createLink(stage.toPath(), backup.toPath())
                val current = Json.parseToJsonElement(ledger.readText()).jsonObject
                ledger.writeText(JsonObject(current - setOf("publish_move_v2", "installed_v2") + mapOf(
                    "stage_inode" to JsonPrimitive(JvmFileNamespace.identity(backup)),
                    "version" to JsonPrimitive(TrashTree.capture(backup, hashContents = false).fingerprint),
                )).toString())
            } else {
                Files.move(retained.toPath(), stage.toPath())
            }
            var denied = 0
            faults.onSync = { dir ->
                if (dir == stageDir && !stage.exists()) {
                    denied++
                    throw IOException("after stage unlink")
                }
            }
            assertFailsWith<IOException> { operation.purgeConfirmedTrash(operation.previewTrash(token)) }
            assertFalse(stage.exists())
            assertEquals(1, denied)
            assertContains(journal.readText(), "CONFIRMED")
            assertTrue(ops(root, faults).trashEntries().isEmpty()) // Resume the affirmative purge.
            assertEquals(2, denied)
            assertContentEquals(byteArrayOf(2, 7), backup.readBytes())
            assertTrue(journal.exists() && ledger.exists())

            // A replacement stage parent (even empty) cannot prove the prior unlink was durable.
            faults.onSync = {}
            val detached = File(root, "detached-stage")
            Files.move(stageDir.toPath(), detached.toPath())
            assertTrue(stageDir.mkdir())
            assertTrue(operation.trashEntries().isEmpty())
            assertContentEquals(byteArrayOf(2, 7), backup.readBytes())
            assertTrue(journal.exists() && ledger.exists())
            Files.delete(stageDir.toPath())
            Files.move(detached.toPath(), stageDir.toPath())

            // If a staging name reappears DURING sync, verification must fail before unlinking trash.
            val reappeared = if (legacy) stage else File(stageDir, "${ledger.nameWithoutExtension}.candidate")
            faults.onSync = { dir -> if (dir == stageDir && !reappeared.exists()) reappeared.writeText("foreign") }
            assertTrue(operation.trashEntries().isEmpty())
            assertEquals("foreign", reappeared.readText())
            assertContentEquals(byteArrayOf(2, 7), backup.readBytes())
            assertTrue(journal.exists() && ledger.exists())
            Files.delete(reappeared.toPath())
            faults.onSync = {}
            assertTrue(operation.trashEntries().isEmpty())
            assertFalse(backup.exists() || journal.exists() || ledger.exists())
        }
    }

    @Test fun `purge retry still fences staging when the publication ledger is already gone`() {
        val root = temp.newFolder().canonicalFile
        val faults = Faults()
        val operation = ops(root, faults)
        operation.publishDocumentExport("ledger", "pdf", byteArrayOf(8))
        val token = operation.trashWorkspaceItem(operation.workspaceDeletePage().items.single()).content.substringAfter("undo_token=")
        val journal = File(root, ".tool-state/undo/$token.json")
        val backup = File(root, ".tool-state/trash/$token")
        val ledgerDir = File(root, ".tool-state/managed-exports")
        val stageDir = File(root, ".tool-state/managed-stage")
        faults.onSync = { dir -> if (dir == ledgerDir && dir.listFiles()!!.isEmpty()) throw IOException("after ledger unlink") }
        assertFailsWith<IOException> { operation.purgeConfirmedTrash(operation.previewTrash(token)) }
        assertFalse(backup.exists())
        assertTrue(ledgerDir.listFiles()!!.isEmpty())
        val data = Json.parseToJsonElement(journal.readText()).jsonObject
        assertEquals("PAYLOAD_REMOVED", data.str("managed_export_purge"))
        assertEquals(JvmFileNamespace.bind(stageDir).id, data.getValue("managed_purge_stage").jsonObject.str("parent"))
        faults.onSync = { dir -> if (dir == stageDir) throw IOException("stage sync unavailable on replay") }
        assertTrue(operation.trashEntries().isEmpty())
        assertTrue(journal.exists())
        faults.onSync = {}
        assertTrue(operation.trashEntries().isEmpty())
        assertFalse(journal.exists())
    }

    @Test fun `legacy QUICK_TREE restores a single backup and retires an exact dual-name backup`() {
        for (both in listOf(false, true)) {
            val root = temp.newFolder().canonicalFile
            val token = UUID.randomUUID().toString()
            val live = File(root, ".tool-state/quick-published/legacy.pdf").apply { parentFile.mkdirs() }
            val backup = File(root, ".tool-state/trash/$token").apply { parentFile.mkdirs(); writeText("legacy synthetic") }
            JvmFileNamespace.identity(backup) // Initialize the synthetic Windows inode marker before the legacy snapshot.
            if (both) Files.createLink(live.toPath(), backup.toPath())
            val log = File(root, ".tool-state/undo/$token.json").apply { parentFile.mkdirs() }
            log.writeText(buildJsonObject {
                put("kind", "deleted"); put("target", live.path); put("other", backup.path)
                put("quick_inode_fingerprint", TrashTree.capture(backup).fingerprint)
                put("directory_undo_phase", if (both) "PENDING_DELETE" else "COMMITTED")
            }.toString())
            assertFalse(ops(root).restoreToken(token).isError)
            assertEquals("legacy synthetic", live.readText())
            assertFalse(backup.exists())
            assertFalse(log.exists())
        }
    }
}
