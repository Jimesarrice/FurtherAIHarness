package dev.aiharness.agent

import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StorageInventoryTest {
    @get:Rule val temp = TemporaryFolder()

    private fun inventory(root: File) = StorageInventory(
        File(root, "private/files"), File(root, "private/cache"), File(root, "private/code_cache"),
        File(root, "private/no_backup"), File(root, "external/files"), File(root, "external/cache"),
    )
    private fun put(root: File, relative: String, bytes: Int) = File(root, relative).apply {
        parentFile.mkdirs()
        writeBytes(ByteArray(bytes))
    }

    @Test fun `summary has disjoint categories with preferences totals only and trash drilldown only`() {
        val root = temp.newFolder()
        put(root, "private/shared_prefs/synthetic.xml", 2)
        put(root, "private/files/agent-files/note.txt", 3)
        put(root, "private/files/agent-files/.tool-state/trash/staged.txt", 5)
        put(root, "external/files/qwen_image21/model", 7)
        put(root, "external/files/.qwen_image21.download/staging", 11)
        put(root, "external/files/fixture", 13)
        put(root, "external/cache/fixture", 17)
        val inventory = inventory(root)
        val summary = inventory.summary().associate { it.id to it.size.bytes }
        assertEquals(58L, summary.values.sum())
        assertEquals(18L, summary["image_models"])
        assertEquals(13L, summary["other_external"])
        assertEquals(17L, summary["external_cache"])
        assertEquals(8L, summary["workspace"])
        assertTrue("trash" !in summary)
        val trash = inventory.details("trash", 0)
        assertEquals(5L, trash.total.size.bytes)
        assertEquals(listOf("trash"), trash.items.map { it.name })
        val preferences = inventory.details("preferences", 0)
        assertEquals(2L, preferences.total.size.bytes)
        assertFalse(preferences.discloseEntries)
        assertEquals(0, preferences.count)
        assertTrue(preferences.items.isEmpty())
        val workspace = inventory.details("workspace", 0)
        assertTrue(workspace.discloseEntries)
        assertEquals(listOf(".tool-state", "note.txt"), workspace.items.map { it.name })
    }

    @Test fun `unavailable categories are retained and mixed totals are partial`() {
        val root = temp.newFolder()
        put(root, "private/cache/demo", 13)
        val inventory = StorageInventory(
            File(root, "private/files"), File(root, "private/cache"), File(root, "private/code_cache"),
            File(root, "private/no_backup"), null, null,
        )
        val rows = inventory.summary().associateBy { it.id }
        val external = listOf("image_models", "other_external", "external_cache").map(rows::getValue)
        assertTrue(external.all { it.root == null })
        assertFalse(StorageInventory.aggregate(external).available)
        val cache = rows.getValue("cache")
        val mixed = StorageInventory.aggregate(listOf(cache, rows["external_cache"]))
        assertEquals(StorageFiles.Size(13, 1), mixed.size)
        assertTrue(mixed.available && mixed.incomplete)
        assertTrue(StorageInventory.aggregate(rows.values).incomplete)
        val complete = StorageInventory.aggregate(listOf(cache))
        assertEquals(mixed.size, complete.size)
        assertTrue(complete.available)
        assertFalse(complete.incomplete)
    }

    @Test fun `inventory pages sorted names without overlap and handles terminal offsets`() {
        val root = temp.newFolder()
        val inventory = inventory(root)
        val empty = inventory.details("workspace", 0)
        assertEquals(0, empty.count)
        assertEquals(0, empty.nextOffset)
        assertFalse(empty.listIncomplete)
        val names = (0..100).map { "item-${it.toString().padStart(3, '0')}.txt" }
        for (name in names.take(100).asReversed()) put(root, "private/files/agent-files/$name", 1)
        val exact = inventory.details("workspace", 0)
        assertEquals(100, exact.count)
        assertEquals(100, exact.nextOffset)
        assertFalse(exact.listIncomplete)
        assertEquals(names.take(100), exact.items.map { it.name })
        assertTrue(inventory.details("workspace", 100).items.isEmpty())
        put(root, "private/files/agent-files/${names.last()}", 1)
        val page = inventory.details("workspace", 0)
        val last = inventory.details("workspace", page.nextOffset)
        assertEquals(101, page.count)
        assertEquals(100, page.nextOffset)
        assertEquals(101, last.nextOffset)
        assertFalse(page.listIncomplete || last.listIncomplete)
        assertEquals(names, (page.items + last.items).map { it.name })
        for (offset in listOf(101, 102, 100_000)) {
            val beyond = inventory.details("workspace", offset)
            assertTrue(beyond.items.isEmpty())
            assertEquals(101, beyond.nextOffset)
        }
        for (offset in listOf(-1, 100_001)) {
            assertFailsWith<IllegalArgumentException> { inventory.details("workspace", offset) }
        }
    }
}
