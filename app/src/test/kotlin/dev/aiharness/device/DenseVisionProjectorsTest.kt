package dev.aiharness.device

import java.io.File
import java.nio.file.attribute.FileTime
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DenseVisionProjectorsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun pairsRenamedWeightsByDigestAndSharesProjectorAcrossQuants() {
        val modelDir = temp.newFolder("models")
        val projectorDir = temp.newFolder("projectors")
        val quantA = fixture("2b-a", "qwen-2b-a.gguf", "aaa")
        val quantB = fixture("2b-b", "qwen-2b-b.gguf", "bbb")
        val other = fixture("4b", "qwen-4b.gguf", "ccc")
        val projector = fixture("proj-2b", "mmproj-2b.gguf", "xyz")
        val installed = File(projectorDir, projector.fileName).apply { writeText("xyz") }
        val models = listOf(
            modelDir.model("renamed.gguf", "aaa"),
            modelDir.model("qwen-2b-b.gguf", "bbb"),
            modelDir.model("qwen-2b-a.gguf", "ccc"),
            modelDir.model("wrong.gguf", "ddd"),
            modelDir.model("qwen4.gguf", "aaa").copy(isQwen4 = true),
        )
        val verifier = DenseVisionProjectors()
        val descriptors = listOf(DownloadableVisionProjector(projector, setOf(quantA.id, quantB.id)))
        val snapshot = verifier.snapshot(models, projectorDir, descriptors, listOf(quantA, quantB, other))
        assertEquals(mapOf(projector.id to installed), snapshot.installed)
        assertEquals(mapOf("renamed.gguf" to installed, "qwen-2b-b.gguf" to installed), snapshot.byModel)
    }

    @Test fun sameSizeReplacementAndDeletionInvalidateCachedPairing() {
        val modelDir = temp.newFolder("models")
        val projectorDir = temp.newFolder("projectors")
        val model = modelDir.model("renamed.gguf", "aaa")
        val chat = fixture("2b", "2b.gguf", "aaa")
        val projector = fixture("proj-2b", "mmproj-2b.gguf", "xyz")
        val installed = File(projectorDir, projector.fileName).apply { writeText("xyz") }
        val verifier = DenseVisionProjectors()
        val descriptors = listOf(DownloadableVisionProjector(projector, setOf(chat.id)))
        fun snapshot() = verifier.snapshot(listOf(model), projectorDir, descriptors, listOf(chat))
        assertEquals(installed, snapshot().byModel[model.name])

        val oldTime = Files.getLastModifiedTime(installed.toPath()).toMillis()
        installed.writeText("abc")
        Files.setLastModifiedTime(installed.toPath(), FileTime.fromMillis(oldTime + 5000))
        assertTrue(snapshot().installed.isEmpty())
        assertNull(snapshot().byModel[model.name])

        installed.writeText("xyz")
        Files.setLastModifiedTime(installed.toPath(), FileTime.fromMillis(oldTime + 10000))
        assertEquals(installed, snapshot().byModel[model.name])
        assertTrue(installed.delete())
        assertTrue(snapshot().installed.isEmpty())
        assertNull(snapshot().byModel[model.name])
        assertTrue(model.file.isFile)
    }

    private fun File.model(name: String, content: String): LocalModelInfo =
        LocalModelInfo(name, File(this, name).apply { writeText(content) })

    private fun fixture(id: String, name: String, content: String): DownloadableModel {
        val file = temp.newFile().apply { writeText(content) }
        return DownloadableModel(id, id, name, file.length(), FileDigest.sha256(file), 0, sources = emptyList())
    }
}
