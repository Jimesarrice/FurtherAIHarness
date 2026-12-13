package dev.aiharness.feature.workspace

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.FileTime
import org.junit.Assume.assumeNoException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileBrowserModelTest {
    @Test
    fun listPutsFoldersFirstAndSortsEachGroupByNewest() = withTempDirectory { temp ->
        val root = File(temp, "agent-files").apply { mkdir() }
        val browser = FileBrowserModel(root)
        val oldFolder = File(root, "older-folder").apply { mkdir() }
        File(root, "newer-folder").apply { mkdir() }.setTime(2)
        File(root, "newest.PNG").apply { writeText("1234") }.setTime(4)
        File(root, "older.PDF").apply { writeText("test") }.setTime(3)
        File(root, ".ignore").writeText("hidden")
        File(root, ".tool-state").apply { mkdir() }
        File(oldFolder, ".other").writeText("hidden")
        File(oldFolder, "notes.md").writeText("notes")
        oldFolder.setTime(1)

        val entries = browser.list("")
        assertEquals(listOf("newer-folder", "older-folder", "newest.PNG", "older.PDF"), entries.map { it.name })
        assertEquals(listOf(BrowserFileKind.FOLDER, BrowserFileKind.FOLDER, BrowserFileKind.IMAGE, BrowserFileKind.PDF), entries.map { it.kind })
        assertEquals(4, entries[2].size.toInt())
        assertEquals(4_000L, entries[2].modifiedAt)
        assertEquals("older-folder/notes.md", browser.list("older-folder").single().relativePath)
    }

    @Test
    fun containmentRejectsSiblingPrefixesTraversalAndHiddenPaths() = withTempDirectory { temp ->
        val root = File(temp, "agent-files").apply { mkdir() }
        val sibling = File(temp, "agent-files-outside").apply { mkdir() }
        val visible = File(root, "visible.txt").apply { writeText("visible") }
        File(root, ".tool-state").apply { mkdir() }.resolve("private.txt").writeText("private")
        val browser = FileBrowserModel(root)

        assertEquals(root.toPath().toRealPath(), browser.checkedPath(""))
        assertEquals(visible.canonicalFile, browser.regularFile("visible.txt"))
        for (blocked in listOf(sibling.absolutePath, "../${sibling.name}", "new/../visible.txt", ".tool-state/private.txt")) {
            assertFailsWith<IOException>(blocked) { browser.checkedPath(blocked) }
        }
    }

    @Test
    fun rejectsLinkAliasesAndRecursiveDeleteDoesNotFollowLinks() = withTempDirectory { temp ->
        val root = File(temp, "agent-files").apply { mkdir() }
        val outside = File(temp, "outside").apply { mkdir() }
        val target = File(outside, "keep.txt").apply { writeText("safe") }
        val folder = File(root, "folder").apply { mkdir() }
        val link = folder.resolve("link").toPath()
        try {
            Files.createSymbolicLink(link, outside.toPath())
        } catch (e: IOException) {
            // Windows hosts may not grant the test process permission to create symlinks.
            assumeNoException(e)
        }
        val browser = FileBrowserModel(root)
        assertTrue(browser.list("folder").isEmpty())
        assertFailsWith<IOException> { browser.regularFile("folder/link/keep.txt") }
        assertEquals(FileNameProblem.EXISTS, validateBrowserName(folder.toPath(), "link"))
        browser.delete(browser.list("").single())
        assertFalse(Files.exists(link, NOFOLLOW_LINKS))
        assertEquals("safe", target.readText())
    }

    @Test
    fun validatesNamesAndDoesNotOverwriteExistingFiles() = withTempDirectory { temp ->
        val root = File(temp, "agent-files").apply { mkdir() }
        val existing = File(root, "same.txt").apply { writeText("existing") }
        val source = File(root, "original.txt").apply { writeText("original") }
        val browser = FileBrowserModel(root)
        val entry = browser.list("").single { it.name == source.name }
        for (invalid in listOf("", "  ", ".hidden", ".tool-state", "..", "x/y", "x\\y", "x\u0000y")) {
            assertEquals(FileNameProblem.INVALID, browser.rename(entry, invalid), invalid)
            assertEquals(FileNameProblem.INVALID, browser.createFolder("", invalid), invalid)
        }
        assertEquals(FileNameProblem.EXISTS, browser.rename(entry, existing.name))
        assertEquals(FileNameProblem.EXISTS, browser.createFolder("", existing.name))
        assertEquals("existing", existing.readText())
        assertEquals("original", source.readText())
        assertNull(browser.rename(entry, "修改版.txt"))
        assertFalse(source.exists())
        assertEquals("original", root.resolve("修改版.txt").readText())
    }

    @Test
    fun supportsCreatingAndDeletingNestedFoldersFromAMissingRoot() = withTempDirectory { temp ->
        val root = File(temp, "agent-files")
        val browser = FileBrowserModel(root)
        assertTrue(browser.list("").isEmpty())
        assertNull(browser.createFolder("", "reports"))
        assertNull(browser.rename(browser.list("").single(), "exports-old"))
        assertNull(browser.createFolder("exports-old", "2026"))
        root.resolve("exports-old/2026/report.txt").writeText("report")
        root.resolve("exports-old/2026/.hidden").writeText("hidden")
        browser.delete(browser.list("").single())
        assertTrue(browser.list("").isEmpty())
        assertFalse(root.resolve("exports-old").exists())
    }

    @Test
    fun protectedStateSurvivesRecursiveDeleteAndFolderRename() = withTempDirectory { temp ->
        val root = File(temp, "agent-files").apply { mkdir() }
        val folder = File(root, "folder").apply { mkdir() }
        val document = folder.resolve("document.txt").apply { writeText("keep this too") }
        val state = folder.resolve(".hidden/.tool-state").apply { mkdirs() }.resolve("state.txt").apply { writeText("keep") }
        val browser = FileBrowserModel(root)
        val entry = browser.list("").single()
        assertFailsWith<ProtectedFolderException> { browser.rename(entry, "renamed") }
        assertFailsWith<ProtectedFolderException> { browser.delete(entry) }
        assertEquals("keep", state.readText())
        assertEquals("keep this too", document.readText())
    }

    @Test
    fun managedExportsAreReadableButCannotBeMutatedAndSiblingsStayEditable() = withTempDirectory { root ->
        val folder = root.resolve("exports/managed").apply { mkdirs() }
        folder.resolve("review.pdf").writeText("synthetic PDF")
        folder.resolve("review.docx").writeText("synthetic DOCX")
        val browser = FileBrowserModel(root)
        val exportRoot = browser.list("").single()
        val managed = browser.list("exports").single()
        val files = browser.list("exports/managed").associateBy { it.kind }
        val pdf = files.getValue(BrowserFileKind.PDF)
        val docx = files.getValue(BrowserFileKind.OFFICE)
        assertEquals("synthetic PDF", browser.regularFile(pdf.relativePath).readText())
        assertEquals("synthetic DOCX", browser.regularFile(docx.relativePath).readText())
        for (entry in listOf(exportRoot, managed, pdf, docx)) {
            assertFailsWith<ManagedExportException> { browser.rename(entry, "renamed") }
            assertFailsWith<ManagedExportException> { browser.delete(entry) }
        }
        assertFailsWith<ManagedExportException> { browser.saveText(pdf.relativePath, "synthetic PDF", "changed") }
        assertFailsWith<ManagedExportException> { browser.createFolder(managed.relativePath, "new") }
        assertNull(browser.createFolder("exports", "siblings"))
        val editable = root.resolve("exports/siblings/note.md").apply { writeText("first") }
        browser.saveText("exports/siblings/note.md", "first", "edited")
        assertEquals("edited", editable.readText())
        browser.delete(browser.list("exports").single { it.name == "siblings" })
        assertTrue(browser.regularFile(pdf.relativePath).isFile)
    }

    @Test
    fun detectsTextByExtensionForIconsAndDecodesOnlyBoundedUtf8() = withTempDirectory { temp ->
        val text = temp.resolve("notes.YAML").apply { writeText("你好\n") }
        assertEquals(BrowserFileKind.TEXT, fileKind(text))
        assertEquals("你好\n", readEditableText(text))
        val extensionless = temp.resolve("README").apply { writeText("Plain text") }
        assertEquals("Plain text", readEditableText(extensionless))

        text.writeBytes(byteArrayOf(0xc3.toByte(), 0x28)) // Invalid UTF-8 even with a text extension.
        assertNull(readEditableText(text))
        text.writeText("x\u0000y")
        assertNull(readEditableText(text))
        text.writeText("a".repeat(MAX_EDIT_BYTES))
        assertEquals(MAX_EDIT_BYTES, readEditableText(text)?.length)
        text.appendText("b")
        assertNull(readEditableText(text))
    }

    @Test
    fun atomicallyReplacesTextAndPreservesConcurrentChanges() = withTempDirectory { temp ->
        val browser = FileBrowserModel(temp)
        val target = temp.resolve("notes.txt").apply { writeText("draft") }
        browser.saveText(target.name, original = "draft", text = "完成\n")
        assertEquals("完成\n", target.readText())
        assertFailsWith<TextFileChangedException> { browser.saveText(target.name, original = "draft", text = "stale edit") }
        assertFailsWith<TextFileTooLargeException> {
            browser.saveText(target.name, original = "完成\n", text = "文".repeat(MAX_EDIT_BYTES / 2))
        }
        assertEquals("完成\n", target.readText())
        assertEquals(listOf(target.name), temp.list()?.toList())
    }

    private fun File.setTime(seconds: Long) {
        Files.setLastModifiedTime(toPath(), FileTime.fromMillis(seconds * 1_000L))
    }

    private fun withTempDirectory(test: (File) -> Unit) {
        val temp = Files.createTempDirectory("file-browser-test").toFile()
        try {
            test(temp)
        } finally {
            temp.deleteRecursively()
        }
    }
}
