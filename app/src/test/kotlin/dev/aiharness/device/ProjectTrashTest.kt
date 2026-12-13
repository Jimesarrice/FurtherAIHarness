package dev.aiharness.device

import dev.aiharness.agent.TrashConfirmation
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectTrashTest {
    @get:Rule val temp = TemporaryFolder()
    private val apk = ProjectTrash.Kind.APK
    private val video = ProjectTrash.Kind.VIDEO

    @Test fun partitionPurgeReportsFailedEntryAndPreservesUnreviewedFiles() {
        val root = temp.newFolder("fixture-root").canonicalFile
        val trash = File(root, ".aih-trash").apply { mkdir() }
        val location = ProjectTrash.Location(ProjectTrash.Root(root, 0, ProjectTrash.identity(root)),
            trash, ProjectTrash.identity(trash))
        fun backup(name: String, vararg markers: String) = File(trash, "$name--${UUID.randomUUID()}").apply {
            assertTrue(mkdir())
            for (marker in markers) File(this, marker).writeText("{}")
            File(this, "content.txt").writeText("synthetic")
        }
        val blocked = backup("blocked", apk.marker)
        val clean = backup("clean", apk.marker)
        val ambiguous = backup("ambiguous", apk.marker, video.marker)
        val unknown = backup("unknown")
        val otherType = backup("video-0123456789abcdef", video.marker)
        val export = File(root, "export.mp4").apply { writeText("external fixture") }
        val current = ProjectTrash.entries(location, apk) { error("APK title needs no video parser") }
        assertEquals(setOf(blocked.name, clean.name), current.map { it.token }.toSet())
        assertEquals(listOf(otherType.name), ProjectTrash.entries(location, video) { "Fixture video" }.map { it.token })
        val preview = ProjectTrash.preview(current, isPartition = true)
        var visited = 0
        val result = ProjectTrash.purge(preview, current) {
            // Deterministic fixture: a new file appears after the all-item check, before exact-path deletion.
            if (current[visited++].token == blocked.name) File(blocked, "new.txt").writeText("not reviewed")
            location
        }
        assertEquals(1, result.deleted)
        assertEquals(listOf(blocked.name), result.failures.map { it.token })
        assertFalse(clean.exists())
        assertTrue(File(blocked, apk.marker).isFile)
        assertTrue(File(blocked, apk.purgeMarker).isFile)
        assertFalse(File(blocked, "content.txt").exists())
        assertFalse(ProjectTrash.restorable(blocked, apk))
        assertEquals("not reviewed", File(blocked, "new.txt").readText())
        val remainder = ProjectTrash.entries(location, apk) { "" }
        assertFails { ProjectTrash.purge(preview, remainder) { location } }
        // Retrying requires a new preview and does not depend on the original type file surviving.
        assertTrue(File(blocked, apk.marker).delete())
        val partial = ProjectTrash.entries(location, apk) { "" }
        assertEquals(listOf(blocked.name), partial.map { it.token })
        assertFalse(ProjectTrash.restorable(blocked, apk))
        val retry = ProjectTrash.purge(ProjectTrash.preview(partial, false), partial) { location }
        assertEquals(1, retry.deleted)
        assertFalse(blocked.exists())
        assertTrue(ambiguous.isDirectory && unknown.isDirectory && otherType.isDirectory)
        assertEquals("external fixture", export.readText())
    }
    @Test fun projectAndVideoPreviewsExpireBeforeFirstMutationAndFreshPreviewsWork() {
        val root = temp.newFolder("expiry").canonicalFile
        val trash = File(root, ".aih-trash").apply { mkdir() }
        val location = ProjectTrash.Location(ProjectTrash.Root(root, 0, ProjectTrash.identity(root)), trash, ProjectTrash.identity(trash))
        for ((kind, name) in listOf(apk to "fixture", video to "video-0123456789abcdef")) {
            val backup = File(trash, "$name--${UUID.randomUUID()}").apply { mkdir() }
            File(backup, kind.marker).writeText("{}")
            val payload = File(backup, "content").apply { writeText("fixture") }
            val rows = ProjectTrash.entries(location, kind) { "Fixture video" }
            var now = 42L
            val preview = ProjectTrash.preview(rows, false) { now }
            now += TrashConfirmation.VALID_FOR_NANOS
            assertFails { ProjectTrash.purge(preview, rows, { now }) { location } }
            assertEquals("fixture", payload.readText())
            assertFalse(File(backup, kind.purgeMarker).exists())
            val renewed = ProjectTrash.preview(rows, false) { now }
            var reads = 0
            assertFails { ProjectTrash.purge(renewed, rows, { if (++reads == 1) now else now + TrashConfirmation.VALID_FOR_NANOS }) { location } }
            assertEquals("fixture", payload.readText())
            assertEquals(1, ProjectTrash.purge(renewed, rows, { now }) { location }.deleted)
            assertFalse(backup.exists())
        }
    }
}
