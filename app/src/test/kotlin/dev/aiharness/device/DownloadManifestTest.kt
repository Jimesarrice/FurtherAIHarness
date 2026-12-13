package dev.aiharness.device

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.FileNotFoundException
import java.io.StringReader
import kotlinx.serialization.json.Json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal fun loadBundledDownloadManifest(context: Context) {
    DownloadManifests.initialize { context.assets.open("download-manifest.json").bufferedReader() }.getOrThrow()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadManifestTest {
    @get:Rule val temp = TemporaryFolder()

    private val text get() = ApplicationProvider.getApplicationContext<Context>().assets
        .open("download-manifest.json").bufferedReader().use { it.readText() }
    private val root get() = Json.parseToJsonElement(text).jsonObject

    private fun fixture(name: String) = requireNotNull(javaClass.getResourceAsStream("/$name.json"))
        .bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }

    private fun JsonObject.withSpeech(transform: (JsonObject) -> JsonObject) =
        JsonObject(this + ("speech" to transform(getValue("speech").jsonObject)))

    private fun JsonObject.withZipformer(transform: (List<JsonElement>) -> List<JsonElement>) =
        withSpeech { JsonObject(it + ("zipformerAsr" to JsonArray(transform(it.getValue("zipformerAsr").jsonArray)))) }

    private fun assertRejected(case: String, json: String) {
        val cache = DownloadManifestCache()
        val failure = cache.load { StringReader(json) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && "DOWNLOAD_MANIFEST_INVALID" in failure.message.orEmpty(), case)
        assertEquals(null, cache.loadedOrNull(), case)
        assertSame(failure, assertFailsWith<IllegalStateException> { cache.requireLoaded() }, case)
    }

    @Test fun noLocalImageWeightsInBundledDownloadManifest() {
        val forbidden = listOf("qwen-image-2.1", "qwen_image21", "qwenimage21", "dit_turbo.mnn", "evankuo/")
        assertTrue(forbidden.none { text.contains(it, ignoreCase = true) })
    }

    @Test fun qwen35ProjectorsHavePinnedMirrorsAndOnlyPairWithTheirRepository() {
        val parsed = DownloadManifestLoader.parse(StringReader(text))
        val projectors = parsed.visionProjectors
        assertEquals(listOf(668_227_264L, 672_423_616L, 918_166_080L), projectors.map { it.download.sizeBytes })
        assertEquals(listOf(1, 2, 5), projectors.map { it.modelIds.size })
        assertEquals(parsed.chatModels.filter { it.id.startsWith("qwen3.5-") }.map { it.id }.toSet(),
            projectors.flatMap { it.modelIds }.toSet())
        projectors.forEach { projector ->
            assertEquals(listOf(DownloadMirror.MODELSCOPE, DownloadMirror.HUGGINGFACE_MIRROR, DownloadMirror.HUGGINGFACE),
                projector.download.sources.map { it.mirror })
            assertTrue(parsed.chatModels.none { it.id == projector.download.id })
        }
        val wrongRepo = text.replace("\"modelIds\": [\"qwen3.5-2b-q4km\"]", "\"modelIds\": [\"qwen3.5-4b-q4km\"]")
        assertRejected("wrong projector repository", wrongRepo)
    }

    @Test fun ppOcrManifestHasPinnedFourFileModelScopeFirstAndCompleteHashes() {
        val parsed = DownloadManifestLoader.parse(StringReader(text))
        assertEquals(listOf("ppocrv5-mobile/det.onnx", "ppocrv5-mobile/cls.onnx", "ppocrv5-mobile/rec.onnx", "ppocrv5-mobile/dict.txt"), parsed.ocr.map { it.path })
        assertEquals(listOf(
            "4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae",
            "54379ae5174d026780215fc748a7f31910dee36818e63d49e17dc598ecc82df7",
            "5825fc7ebf84ae7a412be049820b4d86d77620f204a041697b0494669b1742c5",
            "d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b",
        ), parsed.ocr.map { it.sha256 })
        parsed.ocr.forEach { asset ->
            assertEquals(listOf(DownloadMirror.MODELSCOPE, DownloadMirror.HUGGINGFACE_MIRROR, DownloadMirror.HUGGINGFACE),
                asset.sources.map { it.mirror })
            assertTrue(asset.sources[0].url.contains("/resolve/7d0781614ca1a83d5ad9603f713acb2e74855d72/"))
            assertTrue(asset.sources[2].url.contains("/resolve/9e3e86b140e395f7cc8fd546e809def4c7a45ff4/"))
            assertEquals(asset.sources[2].url.replace("https://huggingface.co/", "https://hf-mirror.com/"), asset.sources[1].url)
        }
    }

    @Test fun ocrManifestRejectsUnexpectedPathOrMirror() {
        val root = Json.parseToJsonElement(text).jsonObject
        val ocr = root.getValue("ocr").jsonArray
        val badPath = JsonArray(ocr.mapIndexed { index, node -> if (index == 0) JsonObject(node.jsonObject + ("path" to JsonPrimitive("ppocrv5-mobile/not-det.onnx"))) else node })
        assertRejected("bad OCR path", JsonObject(root + ("ocr" to badPath)).toString())
        val badMirror = JsonArray(ocr.mapIndexed { index, node ->
            if (index != 0) node else {
                val sources = node.jsonObject.getValue("sources").jsonArray
                JsonObject(node.jsonObject + ("sources" to JsonArray(sources.map { JsonObject(it.jsonObject + ("mirror" to JsonPrimitive("SELF_HOSTED"))) })))
            }
        })
        assertRejected("bad OCR mirror", JsonObject(root + ("ocr" to badMirror)).toString())
    }

    @Test fun packagedManifestMatchesBaselineWithApprovedChatAndUrlChanges() {
        val actual = root
        val parsed = DownloadManifestLoader.parse(StringReader(text))
        assertEquals(12, listOf(parsed.tts, parsed.customVoiceTts, parsed.asr, parsed.speakers).sumOf { it.size })
        // Expanded from git show 817b7ac:<path> for the three original Kotlin files, including
        // template URL expansion and CustomVoice's copied tokenizer; never updated from the new manifest.
        val baseline = fixture("download-manifest-baseline-817b7ac")
        assertEquals(3L, actual.getValue("version").jsonPrimitive.long)
        val retiredId = "qwen3.5-35b-a3b-iq4"
        val (retiredChatModels, expectedChatModels) = baseline.getValue("chatModels").jsonArray.partition {
            it.jsonObject.getValue("id").jsonPrimitive.content == retiredId
        }
        assertEquals(1, retiredChatModels.size, "Historical baseline must contain $retiredId exactly once")
        assertTrue(parsed.chatModels.none { it.id == retiredId }, "$retiredId must be absent from the catalog")
        assertEquals(9, parsed.chatModels.size)
        assertEquals(JsonArray(expectedChatModels), JsonArray(actual.getValue("chatModels").jsonArray.drop(1)))
        assertEquals(DownloadableModel(
            id = "gemma-3n-e4b-it-q4km",
            displayName = "Gemma 3n E4B IT · Q4_K_M",
            fileName = "gemma-3n-E4B-it-Q4_K_M.gguf",
            sizeBytes = 4_539_054_208L,
            sha256 = "43b489bb77a81bda85180e7c490d40ad7f1d5c2ce654c9b05e15e104bd3c777e",
            minRamGb = 12,
            sources = listOf(
                MirrorSource(DownloadMirror.MODELSCOPE, "https://modelscope.cn/models/unsloth/gemma-3n-E4B-it-GGUF/resolve/737a31afe770423f580f108c23020fbebb1ef42c/gemma-3n-E4B-it-Q4_K_M.gguf"),
                MirrorSource(DownloadMirror.HUGGINGFACE_MIRROR, "https://hf-mirror.com/unsloth/gemma-3n-E4B-it-GGUF/resolve/90fa8b0e431faeae50c305828bc260d6f71720e1/gemma-3n-E4B-it-Q4_K_M.gguf"),
                MirrorSource(DownloadMirror.HUGGINGFACE, "https://huggingface.co/unsloth/gemma-3n-E4B-it-GGUF/resolve/90fa8b0e431faeae50c305828bc260d6f71720e1/gemma-3n-E4B-it-Q4_K_M.gguf"),
            ),
        ), parsed.chatModels.first())
        val oldSpeech = baseline.getValue("speech").jsonObject
        val newSpeech = actual.getValue("speech").jsonObject
        for (group in listOf("asr", "speakers", "tts")) assertEquals(oldSpeech[group], newSpeech[group], group)
        val oldVivian = oldSpeech.getValue("customVoiceTts").jsonArray
        val newVivian = newSpeech.getValue("customVoiceTts").jsonArray
        val newModel = newVivian.first().jsonObject
        val newSources = newModel.getValue("sources").jsonArray
        val vivianMirror = "https://download.jimesarrice.cn/56809117"
        assertEquals(JsonObject(mapOf(
            "mirror" to JsonPrimitive("SELF_HOSTED"),
            "url" to JsonPrimitive(vivianMirror),
            "httpFallback" to JsonPrimitive(vivianMirror.replace("https:", "http:")),
        )), newSources.last())
        assertEquals(oldVivian, JsonArray(listOf(JsonObject(newModel + ("sources" to JsonArray(newSources.dropLast(1))))) + newVivian.drop(1)))
        val oldDev = baseline.getValue("development").jsonObject
        val newDev = actual.getValue("development").jsonObject
        for (id in listOf("toolchain", "termux")) {
            val release = newDev.getValue(id).jsonObject
            val oldStyleSources = JsonArray(release.getValue("sources").jsonArray.map { source ->
                val entry = source.jsonObject
                val http = entry["httpFallback"] ?: return@map source
                assertEquals(http.jsonPrimitive.content.replace("http:", "https:"), entry.getValue("url").jsonPrimitive.content)
                JsonObject(entry - "httpFallback" + ("url" to http))
            })
            assertEquals(oldDev[id], JsonObject(release + ("sources" to oldStyleSources)), id)
        }
        val oldLinks = oldDev.getValue("links").jsonObject
        assertEquals(JsonObject(oldLinks.mapValues { (_, url) -> JsonPrimitive(url.jsonPrimitive.content.replace("http:", "https:")) }), newDev["links"])
        assertTrue(!text.contains("56674611"))
    }

    @Test fun v1SnapshotRetainsAllLegacyDataAndDoesNotExposeNewGroups() {
        // Project the packaged fixture onto the v1 schema. Its legacy values are independently
        // checked against the historical baseline by the test above.
        val v2 = JsonObject(root + ("version" to JsonPrimitive(2))).withSpeech { JsonObject(it - "senseVoice") }
        val v1 = JsonObject(v2 + ("version" to JsonPrimitive(1))).withSpeech { it.withoutOptInGroups() }
        val cache = DownloadManifestCache()
        val legacy = cache.load { StringReader(v1.toString()) }.getOrThrow()
        val current = DownloadManifestLoader.parse(StringReader(v2.toString()))
        assertEquals(current.copy(zipformerAsr = emptyList(), sileroVad = emptyList()), legacy)
        assertSame(legacy, cache.requireLoaded())
        assertSame(legacy, cache.load { error("A successful v1 snapshot must not be replaced") }.getOrThrow())
    }

    private fun JsonObject.withoutOptInGroups() = JsonObject(this - "zipformerAsr" - "sileroVad")

    @Test fun v2PackagedSpeechGroupsMatchSp14MetadataAndMirrorOrder() {
        val expected = fixture("download-manifest-sp14-speech")
        val parsed = DownloadManifestLoader.parse(StringReader(text))
        fun expectedAssets(group: String) = expected.getValue(group).jsonArray.map { node ->
            val asset = node.jsonObject
            SpeechAsset(
                asset.getValue("path").jsonPrimitive.content,
                asset.getValue("bytes").jsonPrimitive.long,
                asset.getValue("sha256").jsonPrimitive.content,
                buildList {
                    add(MirrorSource(DownloadMirror.MODELSCOPE, asset.getValue("modelscope").jsonPrimitive.content))
                    asset["huggingface"]?.jsonPrimitive?.content?.let { url ->
                        add(MirrorSource(DownloadMirror.HUGGINGFACE_MIRROR, url.replace("https://huggingface.co/", "https://hf-mirror.com/")))
                        add(MirrorSource(DownloadMirror.HUGGINGFACE, url))
                    }
                },
            )
        }
        assertEquals(expectedAssets("zipformerAsr"), parsed.zipformerAsr)
        assertEquals(expectedAssets("sileroVad"), parsed.sileroVad)
        assertEquals(199_056_205L, parsed.zipformerAsr.sumOf { it.bytes })
        assertEquals(2_327_524L, parsed.sileroVad.single().bytes)
    }

    @Test fun legacyZipformerVocabularyWithOnlyPrimaryStillParses() {
        val legacy = root.withZipformer { files ->
            val tokens = files.last().jsonObject
            files.dropLast(1) + JsonObject(tokens + ("sources" to JsonArray(tokens.getValue("sources").jsonArray.take(1))))
        }
        val parsed = DownloadManifestLoader.parse(StringReader(legacy.toString()))
        assertEquals(DownloadMirror.MODELSCOPE, parsed.zipformerAsr.last().sources.single().mirror)
    }

    @Test fun senseVoiceHasPinnedFilesAndMirrorOrder() {
        val parsed = DownloadManifestLoader.parse(StringReader(text))
        fun expected(name: String, size: Long, hash: String) = SpeechAsset("sensevoice-small/$name", size, hash, listOf(
            MirrorSource(DownloadMirror.MODELSCOPE,
                "https://modelscope.cn/models/pengzhendong/sherpa-onnx-sense-voice-zh-en-ja-ko-yue/resolve/73eca47697f980daa3d16112404174b6b950b514/$name"),
            MirrorSource(DownloadMirror.HUGGINGFACE_MIRROR,
                "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/$name"),
            MirrorSource(DownloadMirror.HUGGINGFACE,
                "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/$name"),
        ))
        assertEquals(listOf(
            expected("model.int8.onnx", 239_233_841L, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
            expected("tokens.txt", 315_894L, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
        ), parsed.senseVoice)
    }

    @Test fun legacySpeechLifecycleDoesNotOwnOptInGroups() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        loadBundledDownloadManifest(context)
        val manifest = DownloadManifests.requireLoaded()
        assertEquals(manifest.asr, SpeechAssets.manifest(true))
        assertEquals(manifest.speakers, SpeechAssets.manifest(false))
        assertEquals(manifest.tts, SpeechAssets.ttsManifest())
        assertEquals(manifest.customVoiceTts, SpeechAssets.ttsManifest(customVoice = true))
        val assets = SpeechAssets(syntheticSpeechContext(context, temp.root))
        val optInFiles = (manifest.zipformerAsr + manifest.sileroVad + manifest.senseVoice).flatMap { asset ->
            listOf("", ".part", ".verified").map { suffix ->
                assets.file(asset.path + suffix).apply { parentFile!!.mkdirs(); writeText("fixture") }
            }
        }
        try {
            assertTrue(!assets.hasFiles(true) && !assets.ready(true))
            assertTrue(!assets.hasTtsFiles() && !assets.hasTtsFiles(customVoice = true))
            assets.delete(true)
            assets.delete(false)
            assets.deleteTts()
            assets.deleteTts(customVoice = true)
            for (file in optInFiles) assertEquals("fixture", file.readText())
        } finally {
            optInFiles.forEach { it.delete() }
        }
    }

    @Test fun versionsRequireTheirExactSpeechKeysAndCompleteIsolatedGroups() {
        val correct = root
        val v2 = JsonObject(correct + ("version" to JsonPrimitive(2))).withSpeech { JsonObject(it - "senseVoice") }
        val zipformer = correct.getValue("speech").jsonObject.getValue("zipformerAsr").jsonArray
        val invalid = mapOf(
            "v1 with Zipformer" to JsonObject(v2 + ("version" to JsonPrimitive(1)))
                .withSpeech { JsonObject(it - "sileroVad") }.toString(),
            "v1 with Silero" to JsonObject(v2 + ("version" to JsonPrimitive(1)))
                .withSpeech { JsonObject(it - "zipformerAsr") }.toString(),
            "v2 without Zipformer" to v2.withSpeech { JsonObject(it - "zipformerAsr") }.toString(),
            "v2 without Silero" to v2.withSpeech { JsonObject(it - "sileroVad") }.toString(),
            "v2 with SenseVoice" to JsonObject(correct + ("version" to JsonPrimitive(2))).toString(),
            "v3 without SenseVoice" to correct.withSpeech { JsonObject(it - "senseVoice") }.toString(),
            "missing Zipformer role" to correct.withZipformer { it.dropLast(1) }.toString(),
            "empty Silero" to correct.withSpeech { JsonObject(it + ("sileroVad" to JsonArray(emptyList()))) }.toString(),
            "duplicate Zipformer role" to correct.withZipformer { it.dropLast(1) + it.first() }.toString(),
            "cross-group path into legacy ASR" to text.replaceFirst("zipformer-bilingual-zh-en/encoder", "qwen3-asr-1.7b/encoder"),
            "cross-group path into Zipformer" to text.replaceFirst("silero-v5/silero_vad.onnx", "zipformer-bilingual-zh-en/silero_vad.onnx"),
            "alternate INT8 decoder" to text.replace("decoder-epoch-99-avg-1.onnx", "decoder-epoch-99-avg-1.int8.onnx"),
            "unknown file key" to correct.withZipformer {
                listOf(JsonObject(zipformer.first().jsonObject + ("role" to JsonPrimitive("encoder")))) + it.drop(1)
            }.toString(),
            "duplicate group key" to text.replaceFirst("\"sileroVad\": [", "\"sileroVad\": [], \"sileroVad\": ["),
        )
        for ((name, json) in invalid) assertRejected(name, json)
    }

    @Test fun optInFilesRejectMalformedIntegrityAndNonconformingSources() {
        val correct = root
        fun mutateEncoderSources(transform: (List<JsonElement>) -> List<JsonElement>) = correct.withZipformer { files ->
            val encoder = files.first().jsonObject
            val sources = JsonArray(transform(encoder.getValue("sources").jsonArray))
            listOf(JsonObject(encoder + ("sources" to sources))) + files.drop(1)
        }.toString()
        fun withSileroSourceQuery(mirror: String) = correct.withSpeech { speech ->
            val silero = speech.getValue("sileroVad").jsonArray.single().jsonObject
            val sources = silero.getValue("sources").jsonArray
            val source = sources.map { it.jsonObject }.single { it.getValue("mirror").jsonPrimitive.content == mirror }
            val url = source.getValue("url").jsonPrimitive.content
            val withQuery = JsonObject(source + ("url" to JsonPrimitive("$url?revision=main")))
            val mutated = JsonArray(sources.map { if (it == source) withQuery else it })
            val file = JsonObject(silero + ("sources" to mutated))
            JsonObject(speech + ("sileroVad" to JsonArray(listOf(file))))
        }.toString()
        val invalid = mapOf(
            "malformed bytes" to text.replaceFirst("181895032", "\"181895032\""),
            "malformed hash" to text.replaceFirst(Regex("\"sha256\": \"8fa764[0-9a-f]+\""), "\"sha256\": \"bad\""),
            "reversed mirrors" to mutateEncoderSources { it.reversed() },
            "missing primary" to mutateEncoderSources { it.drop(1) },
            "missing backup" to mutateEncoderSources { it.take(1) },
            "duplicate mirror" to mutateEncoderSources { listOf(it.first(), it.first()) },
            "tokens backup without primary" to correct.withZipformer { files ->
                val tokens = files.last().jsonObject
                files.dropLast(1) + JsonObject(tokens + ("sources" to JsonArray(tokens.getValue("sources").jsonArray.drop(1))))
            }.toString(),
            "mutable revision" to text.replaceFirst(Regex("/resolve/[0-9a-f]{40}/encoder-epoch"), "/resolve/main/encoder-epoch"),
            "wrong remote file" to text.replaceFirst(Regex("/resolve/([0-9a-f]{40})/encoder-epoch"), "/resolve/$1/decoder-epoch"),
            "ModelScope query override" to withSileroSourceQuery("MODELSCOPE"),
            "Hugging Face query override" to withSileroSourceQuery("HUGGINGFACE"),
            "http source" to text.replaceFirst("https://modelscope.cn/models/deepghs", "http://modelscope.cn/models/deepghs"),
            "self-hosted backup" to mutateEncoderSources { sources ->
                listOf(sources.first(), JsonObject(mapOf(
                    "mirror" to JsonPrimitive("SELF_HOSTED"),
                    "url" to JsonPrimitive("https://download.jimesarrice.cn/fixture"),
                )))
            },
        )
        for ((name, json) in invalid) assertRejected(name, json)
    }

    @Test fun invalidManifestIsRejectedAsAWhole() {
        val correct = text
        val invalid = mapOf(
            "version" to correct.replaceFirst("\"version\": 3", "\"version\": 4"),
            "duplicate key" to correct.replaceFirst("\"version\": 3", "\"version\": 3, \"version\": 3"),
            "unknown key" to correct.replaceFirst("\"version\": 3", "\"version\": 3, \"unknown\": 1"),
            "sha256" to correct.replaceFirst("aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223", "invalid"),
            "zero bytes" to correct.replaceFirst("1280835840", "0"),
            "fractional bytes" to correct.replaceFirst("1280835840", "1280835840.0"),
            "quoted bytes" to correct.replaceFirst("1280835840", "\"1280835840\""),
            "overflow" to correct.replaceFirst("1280835840", "9223372036854775808"),
            "path traversal" to correct.replaceFirst("speakers/embedding.onnx", "speakers/../embedding.onnx"),
            "duplicate path" to correct.replaceFirst("speakers/embedding.onnx", "speakers/segmentation.onnx"),
            "duplicate ID" to correct.replaceFirst("qwen3.5-4b-q4km", "qwen3.5-2b-q4km"),
            "downgraded primary" to correct.replaceFirst("https://www.modelscope.cn", "http://www.modelscope.cn"),
            "wrong mirror host" to correct.replaceFirst("https://www.modelscope.cn", "https://evil.example"),
            "credentials" to correct.replaceFirst("https://www.modelscope.cn", "https://user:pw@www.modelscope.cn"),
            "cleartext elsewhere" to correct.replaceFirst("http://download.jimesarrice.cn", "http://evil.example"),
            "different fallback path" to correct.replaceFirst("http://download.jimesarrice.cn/56809117", "http://download.jimesarrice.cn/other"),
            "wrong source order" to Json.parseToJsonElement(correct).jsonObject.let { root ->
                val chat = root.getValue("chatModels").jsonArray
                val first = chat.first().jsonObject
                val reversed = JsonArray(first.getValue("sources").jsonArray.reversed())
                JsonObject(root + ("chatModels" to JsonArray(listOf(JsonObject(first + ("sources" to reversed))) + chat.drop(1)))).toString()
            },
            "non-JSON boolean" to correct.replaceFirst("\"lab\": false", "\"lab\": FALSE"),
            "non-JSON escape" to correct.replaceFirst("Qwen3.5 2B", "Qwen3.5 \\2B"),
            "exponent bytes" to correct.replaceFirst("1280835840", "1280835840e0"),
            "trailing document" to "$correct {}",
        )
        for ((name, source) in invalid) {
            assertTrue(correct != source, "Mutation not applied: $name")
            val result = DownloadManifestCache().load { StringReader(source) }
            assertTrue(result.isFailure, "Invalid manifest accepted: $name")
        }
    }

    @Test fun cacheReadsOnceIncludingMissingAssetFailures() {
        val valid = DownloadManifestCache()
        val first = valid.load { StringReader(text) }.getOrThrow()
        assertSame(first, valid.load { error("Asset must not reopen") }.getOrThrow())
        assertSame(first, valid.requireLoaded())

        val missing = DownloadManifestCache()
        val error = missing.load { throw FileNotFoundException("manifest") }.exceptionOrNull()
        assertSame(error, missing.load { error("Asset must not reopen") }.exceptionOrNull())
        assertSame(error, assertFailsWith<IllegalStateException> { missing.requireLoaded() })
    }
}
