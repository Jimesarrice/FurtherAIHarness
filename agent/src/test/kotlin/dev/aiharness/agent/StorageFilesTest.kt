package dev.aiharness.agent

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StorageFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `accounting separates categories and reports a scan cap`() {
        val root = temp.newFolder()
        File(root, "models").mkdir()
        File(root, "models/local.gguf").writeBytes(ByteArray(12))
        File(root, "data").writeBytes(ByteArray(5))
        assertEquals(StorageFiles.Size(17, 2), StorageFiles.measure(root))
        assertEquals(StorageFiles.Size(5, 1), StorageFiles.measure(root, excludeChildren = setOf("models")))
        assertEquals(StorageFiles.Size(12, 1), StorageFiles.measure(root) { it.name == "models" })
        assertTrue(StorageFiles.measure(root, limit = 1).limited)
        assertEquals(StorageFiles.Size(), StorageFiles.measure(File(root, "not-present")))
    }

    @Test fun `symlinks are excluded from measurement and owned cache cleanup`() {
        val root = temp.newFolder()
        val owned = File(root, dev.aiharness.core.engine.ReadAloudCache.DIRECTORY).apply { mkdir() }
        val alias = temp.newFolder()
        val outside = File(temp.newFolder(), "protected.wav").apply { writeBytes(ByteArray(6)) }
        try {
            Files.createSymbolicLink(File(owned, "chat-tts-42.wav").toPath(), outside.toPath())
            Files.createSymbolicLink(File(owned, "nested").toPath(), outside.parentFile.toPath())
            Files.createSymbolicLink(File(alias, owned.name).toPath(), outside.parentFile.toPath())
        } catch (e: Exception) { assumeNoException(e) }
        assertEquals(StorageFiles.Size(), StorageFiles.measure(owned))
        assertTrue(SyntheticReadAloudCache.create(root).preview(Long.MAX_VALUE).entries.isEmpty())
        assertFailsWith<IllegalStateException> { SyntheticReadAloudCache.create(alias).preview(Long.MAX_VALUE) }
        assertTrue(outside.exists())
    }

    @Test fun `tool rejects paths and direct calls and requests confirmation even in Full mode`() = runTest {
        val root = temp.newFolder()
        val original = oldReadAloudFile(root, 41, 4)
        val receipts = mutableListOf<ToolResult>()
        val tool = StorageCacheTool(SyntheticReadAloudCache.create(root), { receipts.add(it) }).definition
        assertTrue(tool.executor.execute("{}").isError)
        val prepare = assertNotNull(tool.prepareApproval)
        assertFailsWith<IllegalArgumentException> { prepare("""{"path":"anywhere"}""") }
        val prepared = prepare("{}")
        val effective = tool.copy(approvalSummary = { prepared.summary })
        var calls = 0
        val deny = ApprovalGate(approver = Approver { _, _, _ -> calls++; false }, mode = { ApprovalMode.FULL })
        assertTrue(deny.decide(effective, "{}") is PreToolDecision.Deny)
        assertEquals(1, calls)
        prepared.declined()
        assertEquals("CACHE_APPROVAL_DENIED", receipts.single().content)
        assertTrue(original.exists())
        val approve = ApprovalGate(approver = Approver { _, _, text -> "4 字节" in text }, mode = { ApprovalMode.FULL })
        val authorized = prepare("{}")
        assertEquals(PreToolDecision.Allow, approve.decide(tool.copy(approvalSummary = { authorized.summary }), "{}"))
        assertFalse(authorized.execute().isError)
        assertTrue(authorized.execute().isError)
        assertFalse(original.exists())
    }
}

internal fun oldReadAloudFile(root: File, id: Int, size: Int) =
    File(root, dev.aiharness.core.engine.ReadAloudCache.DIRECTORY).apply { mkdir() }
        .resolve("chat-tts-$id.wav").apply {
            writeBytes(ByteArray(size))
            Files.setLastModifiedTime(toPath(), FileTime.fromMillis(200_000_000L))
        }
