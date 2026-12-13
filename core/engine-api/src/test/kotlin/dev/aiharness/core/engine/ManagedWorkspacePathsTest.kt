package dev.aiharness.core.engine

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManagedWorkspacePathsTest {
    @Test fun `managed namespace fences mutations but not siblings or lookalike prefixes`() {
        val workspace = File("synthetic-workspace").absoluteFile.toPath()
        for (path in listOf("", "exports", "exports/managed", "exports/managed/report.pdf")) {
            assertTrue(ManagedWorkspacePaths.affectsManaged(workspace, workspace.resolve(path)), path)
        }
        for (path in listOf("exports/other", "exports/managed-backup", "exports-old/managed", "imported/report.pdf")) {
            assertFalse(ManagedWorkspacePaths.affectsManaged(workspace, workspace.resolve(path)), path)
        }
    }
}
