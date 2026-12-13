package dev.aiharness.engine.image

import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.test.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageModelImportTest {
    @get:Rule val tmp = TemporaryFolder()
    private val bytes = "fixture".toByteArray()
    private fun inputs(names: List<String> = ImageModelFiles.base) = names.map { path ->
        ModelInput(path, bytes.size.toLong()) { ByteArrayInputStream(bytes) }
    }

    @Test fun checksBaseEditAndTurboIndependentlyAndRejectsEmptyFiles() {
        val dir = tmp.newFolder()
        ImageModelImporter(dir, { Long.MAX_VALUE }).install(inputs(), {}, { false })
        assertTrue(ImageModelFiles.inspect(dir).baseReady)
        assertFalse(ImageModelFiles.inspect(dir).editReady)
        assertFalse(ImageModelFiles.inspect(dir).turboReady)
        ImageModelImporter(dir, { Long.MAX_VALUE }).install(inputs(ImageModelFiles.base + ImageModelFiles.edit + ImageModelFiles.turbo), {}, { false })
        assertTrue(ImageModelFiles.inspect(dir).editReady)
        assertTrue(ImageModelFiles.inspect(dir).turboReady)
        File(dir, ImageModelFiles.base.last()).writeText("")
        assertFalse(ImageModelFiles.inspect(dir).baseReady)
    }

    @Test fun rejectsInsufficientSpaceBeforeOpeningAnyStream() {
        val dir = File(tmp.newFolder(), "model")
        val items = inputs().map { it.copy(open = { error("must not open") }) }
        val failure = assertFailsWith<ImportFailure> { ImageModelImporter(dir, { 1 }).install(items, {}, { false }) }
        assertEquals(ImportError.NO_SPACE, failure.code)
        assertFalse(dir.exists())
    }

    @Test fun cancelledOrTruncatedImportPreservesOldFolderAndCleansStaging() {
        val parent = tmp.newFolder()
        val dir = File(parent, "model").apply { mkdir() }
        File(dir, "original").writeText("keep")
        val importer = ImageModelImporter(dir, { Long.MAX_VALUE })
        var stop = false
        assertFailsWith<CancellationException> { importer.install(inputs(), { stop = true }, { stop }) }
        val short = inputs().toMutableList().apply { this[0] = this[0].copy(bytes = 99) }
        assertFailsWith<ImportFailure> { importer.install(short, {}, { false }) }
        assertEquals(listOf("model"), parent.list()?.toList())
        assertEquals("keep", File(dir, "original").readText())
    }

    @Test fun refusesUnexpectedAndDuplicatePaths() {
        val dir = File(tmp.newFolder(), "model")
        val importer = ImageModelImporter(dir, { Long.MAX_VALUE })
        assertFailsWith<ImportFailure> { importer.install(inputs() + inputs().first().copy(path = "../evil"), {}, { false }) }
        assertFailsWith<ImportFailure> { importer.install(inputs() + inputs().first(), {}, { false }) }
    }
}
