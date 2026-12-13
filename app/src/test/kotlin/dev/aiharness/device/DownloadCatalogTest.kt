package dev.aiharness.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 下载目录：魔塔优先、抱脸回退；文件/尺寸与 ModelScope 清单一致。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadCatalogTest {
    @Before fun load() { loadBundledDownloadManifest(ApplicationProvider.getApplicationContext()) }

    @Test
    fun sourcesPreferModelScopeThenHuggingFaceMirrorThenOfficial() {
        for (model in DownloadCatalog.entries) {
            assertEquals(listOf(DownloadMirror.MODELSCOPE, DownloadMirror.HUGGINGFACE_MIRROR, DownloadMirror.HUGGINGFACE),
                model.sources.map { it.mirror })
            assertEquals(model.sources[2].url.replace("https://huggingface.co/", "https://hf-mirror.com/"), model.sources[1].url)
            assertTrue(model.sources.all { it.url.startsWith("https://") })
            assertEquals(64, model.sha256.length)
            assertTrue(model.fileName.endsWith(".gguf"))
            assertTrue(model.sizeBytes > 0)
        }
    }

    @Test
    fun publicSourceOrderingPreservesRevisionAndEncodedPathWithoutDuplicates() {
        val path = "/owner/repo/resolve/refs%2Fpr%2F1/sub/model%20file.gguf"
        val official = MirrorSource(DownloadMirror.HUGGINGFACE, "https://huggingface.co$path")
        val chineseMirror = MirrorSource(DownloadMirror.HUGGINGFACE_MIRROR, "https://hf-mirror.com$path")
        val modelScope = MirrorSource(DownloadMirror.MODELSCOPE, "https://modelscope.cn/models/other/repo/resolve/master/model.gguf")
        val custom = MirrorSource(DownloadMirror.SELF_HOSTED, "https://models.example/model.gguf")
        assertEquals(listOf(modelScope, chineseMirror, official, custom), orderedModelSources(listOf(custom, official, modelScope)))
        assertEquals(listOf(chineseMirror, official, custom), orderedModelSources(listOf(official, custom, chineseMirror)))
        assertEquals(listOf(modelScope), orderedModelSources(listOf(modelScope)))
        assertEquals(emptyList<MirrorSource>(), orderedModelSources(emptyList()))
    }

    @Test
    fun mirrorDerivationRequiresPublicHuggingFaceResolveUrl() {
        val path = "/owner/repo/resolve/main/model.gguf"
        for (url in listOf(
            "https://huggingface.co$path?token=fixture",
            "https://user@huggingface.co$path",
            "https://huggingface.co.example$path",
            "https://huggingface.co/api/models/owner/repo",
        )) {
            val sources = listOf(MirrorSource(DownloadMirror.HUGGINGFACE, url))
            assertEquals(sources, orderedModelSources(sources))
        }
    }

    @Test
    fun qwenFamiliesUseVerifiedSizesAndFileNames() {
        val twoB = DownloadCatalog.byId("qwen3.5-2b-q4km")!!
        assertEquals(1_280_835_840L, twoB.sizeBytes)
        assertEquals("Qwen3.5-2B-Q4_K_M.gguf", twoB.fileName)
        assertTrue(twoB.sources[0].url.contains("Qwen3.5-2B-GGUF"))

        val fourB = DownloadCatalog.byId("qwen3.5-4b-q4km")!!
        assertEquals(2_740_937_888L, fourB.sizeBytes)
        assertEquals(
            "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4",
            fourB.sha256,
        )

        val fourBQ8 = DownloadCatalog.byId("qwen3.5-4b-q8")!!
        assertEquals(4_482_403_488L, fourBQ8.sizeBytes)
    }

    @Test
    fun nineBHasFiveRequestedQuantizations() {
        val ids = listOf(
            "qwen3.5-9b-iq2" to "Qwen3.5-9B-UD-IQ2_M.gguf",
            "qwen3.5-9b-iq3" to "Qwen3.5-9B-UD-IQ3_XXS.gguf",
            "qwen3.5-9b-iq4" to "Qwen3.5-9B-IQ4_XS.gguf",
            "qwen3.5-9b-q3" to "Qwen3.5-9B-Q3_K_M.gguf",
            "qwen3.5-9b-q4" to "Qwen3.5-9B-Q4_K_M.gguf",
        )
        assertEquals(5, ids.size)
        for ((id, fileName) in ids) {
            val model = DownloadCatalog.byId(id)!!
            assertEquals(fileName, model.fileName)
            assertTrue(model.minRamGb >= 12)
            assertTrue(model.sources[0].url.contains("Qwen3.5-9B-GGUF"))
        }
        assertEquals(3_649_365_216L, DownloadCatalog.byId("qwen3.5-9b-iq2")!!.sizeBytes)
        assertEquals(5_680_522_464L, DownloadCatalog.byId("qwen3.5-9b-q4")!!.sizeBytes)
    }

    @Test
    fun recommendationFollowsDeviceMemory() {
        assertEquals("qwen3.5-2b-q4km", DownloadCatalog.recommendedFor(6 * 1024)!!.id)
        assertEquals("qwen3.5-4b-q4km", DownloadCatalog.recommendedFor(10 * 1024)!!.id)
        assertEquals("qwen3.5-9b-iq2", DownloadCatalog.recommendedFor(14 * 1024)!!.id)
        assertEquals("qwen3.5-9b-q4", DownloadCatalog.recommendedFor(16 * 1024)!!.id)
        assertFalse(DownloadCatalog.recommendedFor(14 * 1024)!!.lab)
    }

    @Test
    fun fileNamesAreUniqueGguf() {
        val names = DownloadCatalog.entries.map { it.fileName }
        assertEquals(names.size, names.toSet().size)
        assertTrue(names.all { it.endsWith(".gguf") })
    }
}
