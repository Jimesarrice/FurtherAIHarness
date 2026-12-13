package dev.aiharness.device

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class DownloadManifest(
    val chatModels: List<DownloadableModel>,
    val tts: List<SpeechAsset>,
    val customVoiceTts: List<SpeechAsset>,
    val asr: List<SpeechAsset>,
    val speakers: List<SpeechAsset>,
    // Opt-in model groups are isolated from the legacy lifecycle.
    val zipformerAsr: List<SpeechAsset>,
    val sileroVad: List<SpeechAsset>,
    val toolchain: PackageRelease,
    val termux: PackageRelease,
    val links: Map<String, String>,
    val senseVoice: List<SpeechAsset> = emptyList(),
    val semantic: List<SpeechAsset> = emptyList(),
    /** PP-OCRv5 mobile assets. Empty means OCR is deliberately unavailable. */
    val ocr: List<SpeechAsset> = emptyList(),
    val visionProjectors: List<DownloadableVisionProjector> = emptyList(),
) {
    internal data class PackageRelease(
        val sha256: String,
        val legacySha256: String?,
        val maxBytes: Long,
        val sources: List<MirrorSource>,
    )
}

/** Process-wide snapshot. Never re-read an invalid asset or substitute network-supplied metadata. */
internal object DownloadManifests {
    private val cache = DownloadManifestCache()
    private val initialized = CompletableDeferred<Unit>()

    fun initialize(open: () -> Reader): Result<DownloadManifest> = cache.load(open).also { initialized.complete(Unit) }
    suspend fun awaitInitialization() { initialized.await() }
    fun requireLoaded(): DownloadManifest = cache.requireLoaded()
    fun loadedOrNull(): DownloadManifest? = cache.loadedOrNull()
}

internal class DownloadManifestCache {
    @Volatile private var snapshot: Result<DownloadManifest>? = null

    @Synchronized fun load(open: () -> Reader): Result<DownloadManifest> {
        snapshot?.let { return it }
        return try {
            Result.success(open().use(DownloadManifestLoader::parse))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("DOWNLOAD_MANIFEST_INVALID: 内置下载清单不可用", e))
        }.also { snapshot = it }
    }

    fun requireLoaded(): DownloadManifest = checkNotNull(snapshot) { "DOWNLOAD_MANIFEST_NOT_LOADED" }.getOrThrow()
    fun loadedOrNull(): DownloadManifest? = snapshot?.getOrNull()
}

internal object DownloadManifestLoader {
    private val sha256 = Regex("[0-9a-f]{64}")
    private val positiveInteger = Regex("[1-9][0-9]*")
    private val id = Regex("[a-z0-9][a-z0-9.-]*")
    private val pathSegment = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
    private val hubMirrors = listOf(DownloadMirror.MODELSCOPE, DownloadMirror.HUGGINGFACE)
    private val modelMirrors = hubMirrors + DownloadMirror.SELF_HOSTED
    private val legacySpeechKeys = listOf("tts", "customVoiceTts", "asr", "speakers")
    private val zipformerFiles = setOf(
        "encoder-epoch-99-avg-1.int8.onnx",
        "decoder-epoch-99-avg-1.onnx", // FP32 decoder used by the upstream recipe.
        "joiner-epoch-99-avg-1.int8.onnx",
        "tokens.txt",
    )
    private val pinnedModelPath = Regex("""/[A-Za-z0-9][A-Za-z0-9._-]*/[A-Za-z0-9][A-Za-z0-9._-]*/resolve/[0-9a-f]{40}/([A-Za-z0-9._-]+)""")
    private val linkKeys = setOf("sources", "checksums", "native", "termuxChecksums", "termuxPage")
    // Android JsonReader also accepts mixed-case literals and non-JSON escapes in strict mode.
    private val token = Regex("""[{}\[\],:]|[ \r\n\t]+|"(?:[^"\\\x00-\x1f]++|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+"|[1-9][0-9]*|true|false""")

    fun parse(input: Reader): DownloadManifest {
        val json = input.readText()
        var end = 0
        for (match in token.findAll(json)) {
            require(match.range.first == end) { "Invalid download manifest JSON token" }
            end = match.range.last + 1
        }
        require(end == json.length) { "Invalid download manifest JSON token" }
        val reader = JsonReader(json.reader())
        val root = reader.value(0).obj("version", "chatModels", "speech", "development", optional = setOf("semantic", "ocr", "visionProjectors"))
        require(reader.peek() == JsonToken.END_DOCUMENT) { "Unexpected trailing JSON" }
        val version = root.getValue("version").number()
        val speechKeys = when (version) {
            1L -> legacySpeechKeys
            2L -> legacySpeechKeys + listOf("zipformerAsr", "sileroVad")
            3L -> legacySpeechKeys + listOf("zipformerAsr", "sileroVad", "senseVoice")
            else -> error("Unsupported download manifest version: $version")
        }
        val chat = root.getValue("chatModels").items { node ->
            val entry = node.obj("id", "displayName", "fileName", "sizeBytes", "sha256", "minRamGb", "lab", "sources")
            DownloadableModel(
                entry.text("id").also { require(id.matches(it)) },
                entry.text("displayName"),
                entry.text("fileName").also { require(pathSegment.matches(it) && it.endsWith(".gguf")) },
                entry.getValue("sizeBytes").number(),
                entry.hash("sha256"),
                entry.getValue("minRamGb").number().also { require(it <= Int.MAX_VALUE) }.toInt(),
                entry.getValue("lab") as? Boolean ?: error("Expected boolean lab"),
                orderedModelSources(sources(entry.getValue("sources"), modelMirrors)),
            )
        }
        require(chat.distinctBy { it.id }.size == chat.size) { "Duplicate chat id" }
        require(chat.distinctBy { it.fileName.lowercase() }.size == chat.size) { "Duplicate chat file name" }
        val speech = root.getValue("speech").obj(*speechKeys.toTypedArray())
        val tts = speechAssets(speech.getValue("tts"), "qwen3-tts-0.6b").withOrderedSources()
        val custom = speechAssets(speech.getValue("customVoiceTts"), "qwen3-tts-customvoice-0.6b").withOrderedSources()
        val asr = speechAssets(speech.getValue("asr"), "qwen3-asr-1.7b").withOrderedSources()
        val speakers = speechAssets(speech.getValue("speakers"), "speakers").withOrderedSources()
        val zipformer = speech["zipformerAsr"]?.let {
            pinnedSpeechAssets(it, "zipformer-bilingual-zh-en", zipformerFiles, optionalBackup = setOf("tokens.txt"))
        }.orEmpty()
        val silero = speech["sileroVad"]?.let {
            pinnedSpeechAssets(it, "silero-v5", setOf("silero_vad.onnx"))
        }.orEmpty()
        val senseVoice = speech["senseVoice"]?.let {
            pinnedSpeechAssets(it, "sensevoice-small", setOf("model.int8.onnx", "tokens.txt"))
        }.orEmpty()
        val development = root.getValue("development").obj("toolchain", "termux", "links")
        val toolchain = release(development.getValue("toolchain"), listOf(DownloadMirror.SELF_HOSTED), legacy = true)
        val termux = release(development.getValue("termux"), listOf(DownloadMirror.OFFICIAL, DownloadMirror.SELF_HOSTED))
        val links = development.getValue("links").obj(*linkKeys.toTypedArray()).mapValues { (key, value) ->
            value.text().also {
                val uri = DownloadTransport.uri(it)
                require(uri.scheme == "https" && uri.host == if (key == "termuxPage") "github.com" else DownloadTransport.PUBLISHER)
            }
        }
        val semantic = root["semantic"]?.let {
            pinnedSpeechAssets(it, "bge-small-zh-v1.5", setOf("model.onnx", "vocab.txt"), allowOnnxDirectory = true)
        }.orEmpty()
        val ocr = root["ocr"]?.let(::pinnedOcrAssets).orEmpty()
        val projectors = root["visionProjectors"]?.let { visionProjectors(it, chat) }.orEmpty()
        return DownloadManifest(chat, tts, custom, asr, speakers, zipformer, silero, toolchain, termux,
            Collections.unmodifiableMap(links), senseVoice, semantic, ocr, projectors)
    }

    private fun visionProjectors(value: Any, chat: List<DownloadableModel>): List<DownloadableVisionProjector> {
        val chatById = chat.associateBy { it.id }
        val pairedIds = mutableSetOf<String>()
        val projectors = value.items { node ->
            val entry = node.obj("id", "displayName", "fileName", "sizeBytes", "sha256", "modelIds", "sources")
            val projectorId = entry.text("id")
            require(id.matches(projectorId) && projectorId !in chatById)
            val fileName = entry.text("fileName")
            require(pathSegment.matches(fileName) && fileName.startsWith("mmproj-") && fileName.endsWith(".gguf"))
            require(chat.none { it.fileName.equals(fileName, ignoreCase = true) })
            val mirrors = sources(entry.getValue("sources"), hubMirrors)
            require(mirrors.map { it.mirror } == hubMirrors ||
                mirrors.map { it.mirror } == listOf(DownloadMirror.HUGGINGFACE))
            val repo = Regex("""/unsloth/(Qwen3\.5-(?:2B|4B|9B)-GGUF)/resolve/[0-9a-f]{40}/mmproj-F16\.gguf""")
            val repos = mirrors.map { source ->
                val uri = DownloadTransport.uri(source.url)
                val path = uri.rawPath.removePrefix(if (source.mirror == DownloadMirror.MODELSCOPE) "/models" else "")
                require(uri.rawQuery == null)
                checkNotNull(repo.matchEntire(path)).groupValues[1]
            }
            val repository = repos.distinct().single()
            val modelIds = entry.getValue("modelIds").items { nodeId ->
                nodeId.text().also { modelId ->
                    require(pairedIds.add(modelId)) { "Duplicate projector pairing for $modelId" }
                    val model = chatById.getValue(modelId)
                    require(model.sources.any { source ->
                        source.mirror == DownloadMirror.HUGGINGFACE_MIRROR &&
                            DownloadTransport.uri(source.url).rawPath.startsWith("/unsloth/$repository/resolve/")
                    }) { "Projector repository does not match $modelId" }
                }
            }
            val asset = DownloadableModel(projectorId, entry.text("displayName"), fileName,
                entry.getValue("sizeBytes").number(), entry.hash("sha256"),
                minRamGb = 0, sources = orderedModelSources(mirrors))
            DownloadableVisionProjector(asset, Collections.unmodifiableSet(modelIds.toSet()))
        }
        require(projectors.distinctBy { it.download.id }.size == projectors.size)
        require(projectors.distinctBy { it.download.fileName.lowercase() }.size == projectors.size)
        require(projectors.distinctBy { it.download.sha256 }.size == projectors.size)
        return projectors
    }

    private fun pinnedOcrAssets(value: Any): List<SpeechAsset> {
        if (value is List<*> && value.isEmpty()) return emptyList()
        val directory = "ppocrv5-mobile"
        val upstream = mapOf(
            "det.onnx" to "onnx/PP-OCRv5/det/ch_PP-OCRv5_det_mobile.onnx",
            "cls.onnx" to "onnx/PP-OCRv5/cls/ch_PP-LCNet_x0_25_textline_ori_cls_mobile.onnx",
            "rec.onnx" to "onnx/PP-OCRv5/rec/ch_PP-OCRv5_rec_mobile.onnx",
            "dict.txt" to "paddle/PP-OCRv5/rec/ch_PP-OCRv5_rec_mobile/ppocrv5_dict.txt",
        )
        val assets = speechAssets(value, directory)
        require(assets.map { it.path }.toSet() == upstream.keys.map { "$directory/$it" }.toSet())
        for (asset in assets) {
            val path = upstream.getValue(asset.path.substringAfterLast('/'))
            require(asset.sources.map { it.mirror } == hubMirrors)
            require(asset.sources.map { it.url } == listOf(
                "https://modelscope.cn/models/RapidAI/RapidOCR/resolve/7d0781614ca1a83d5ad9603f713acb2e74855d72/$path",
                "https://huggingface.co/ml-resources/RapidOCR/resolve/9e3e86b140e395f7cc8fd546e809def4c7a45ff4/$path",
            )) { "Invalid PP-OCRv5 source for ${asset.path}" }
        }
        return assets.withOrderedSources()
    }

    private fun pinnedSpeechAssets(
        value: Any,
        directory: String,
        requiredFiles: Set<String>,
        optionalBackup: Set<String> = emptySet(),
        allowOnnxDirectory: Boolean = false,
    ): List<SpeechAsset> {
        val assets = speechAssets(value, directory)
        require(assets.map { it.path }.toSet() == requiredFiles.map { "$directory/$it" }.toSet()) {
            "Missing or unexpected files in speech group $directory"
        }
        for (asset in assets) {
            val fileName = asset.path.substringAfterLast('/')
            val mirrors = asset.sources.map { it.mirror }
            val legacyPrimaryOnly = fileName in optionalBackup && mirrors == hubMirrors.take(1)
            require(mirrors == hubMirrors || legacyPrimaryOnly) { "Invalid mirrors for ${asset.path}" }
            for (source in asset.sources) {
                val uri = DownloadTransport.uri(source.url)
                val path = if (source.mirror == DownloadMirror.MODELSCOPE) {
                    require(uri.rawPath.startsWith("/models/")) { "Invalid ModelScope model path for ${asset.path}" }
                    uri.rawPath.removePrefix("/models")
                } else uri.rawPath
                val pinnedPath = if (allowOnnxDirectory && fileName == "model.onnx") path.replace("/onnx/model.onnx", "/model.onnx") else path
                require(uri.rawQuery == null && pinnedModelPath.matchEntire(pinnedPath)?.groupValues?.get(1) == fileName) {
                    "Expected a fixed-revision source for ${asset.path}"
                }
            }
        }
        return assets.withOrderedSources()
    }

    private fun List<SpeechAsset>.withOrderedSources(): List<SpeechAsset> =
        Collections.unmodifiableList(map { it.copy(sources = orderedModelSources(it.sources)) })

    private fun speechAssets(value: Any, directory: String): List<SpeechAsset> = value.items { node ->
        val entry = node.obj("path", "bytes", "sha256", "sources")
        val path = entry.text("path")
        require(path.startsWith("$directory/") && path.split('/').all { pathSegment.matches(it) }) { "Invalid speech path" }
        require(!listOf(".part", ".verified", ".bundled", ".import").any { path.endsWith(it, ignoreCase = true) })
        SpeechAsset(path, entry.getValue("bytes").number(), entry.hash("sha256"), sources(entry.getValue("sources"), modelMirrors))
    }.also { require(it.distinctBy { asset -> asset.path.lowercase() }.size == it.size) { "Duplicate speech path" } }

    private fun release(value: Any, mirrors: List<DownloadMirror>, legacy: Boolean = false): DownloadManifest.PackageRelease {
        val keys = listOf("sha256", "maxBytes", "sources") + if (legacy) listOf("legacySha256") else emptyList()
        val entry = value.obj(*keys.toTypedArray())
        val hash = entry.hash("sha256")
        val legacyHash = if (legacy) entry.hash("legacySha256") else null
        require(hash != legacyHash)
        val sources = sources(entry.getValue("sources"), mirrors)
        require(sources.map { it.mirror } == mirrors) { "Missing APK source" }
        return DownloadManifest.PackageRelease(hash, legacyHash, entry.getValue("maxBytes").number(), sources)
    }

    private fun sources(value: Any, order: List<DownloadMirror>): List<MirrorSource> = value.items { node ->
        val entry = node.obj("mirror", "url", optional = setOf("httpFallback"))
        val mirror = DownloadMirror.valueOf(entry.text("mirror"))
        val url = entry.text("url")
        val uri = DownloadTransport.uri(url)
        // The manifest declares upstream URLs. Hugging Face mirrors are derived after validation.
        val hosts = when (mirror) {
            DownloadMirror.MODELSCOPE -> setOf("modelscope.cn", "www.modelscope.cn")
            DownloadMirror.HUGGINGFACE_MIRROR -> error("Hugging Face mirror URLs are derived from upstream sources")
            DownloadMirror.HUGGINGFACE -> setOf("huggingface.co")
            DownloadMirror.SELF_HOSTED -> setOf(DownloadTransport.PUBLISHER)
            DownloadMirror.OFFICIAL -> setOf("github.com")
        }
        require(uri.scheme == "https" && uri.port == -1 && uri.host in hosts && uri.rawPath.startsWith('/') && uri.rawPath.length > 1) {
            "Invalid source for $mirror"
        }
        val cleartext = entry["httpFallback"]?.text()
        if (cleartext != null) {
            require(mirror == DownloadMirror.SELF_HOSTED && cleartext == "http:" + url.removePrefix("https:")) {
                "HTTP fallback must match its pinned HTTPS publisher URL"
            }
        }
        MirrorSource(mirror, url, cleartext)
    }.also { sources ->
        val ranks = sources.map { order.indexOf(it.mirror) }
        require(ranks.all { it >= 0 } && ranks.zipWithNext().all { (a, b) -> a < b }) { "Invalid download mirror order" }
    }

    // JsonReader's strict mode tokenizes strings and literals separately. Reject duplicates
    // before a map can silently overwrite them, numbers with coercions, and unbounded nesting.
    private fun JsonReader.value(depth: Int): Any {
        require(depth <= 12) { "Download manifest nested too deeply" }
        return when (peek()) {
            JsonToken.BEGIN_OBJECT -> {
                beginObject()
                val fields = linkedMapOf<String, Any>()
                while (hasNext()) {
                    val key = nextName()
                    require(!fields.containsKey(key)) { "Duplicate download manifest key: $key" }
                    fields[key] = value(depth + 1)
                }
                endObject()
                fields
            }
            JsonToken.BEGIN_ARRAY -> {
                beginArray()
                val items = mutableListOf<Any>()
                while (hasNext()) items.add(value(depth + 1))
                endArray()
                items
            }
            JsonToken.STRING -> nextString()
            JsonToken.NUMBER -> nextString().let {
                require(positiveInteger.matches(it)) { "Expected a positive integer" }
                it.toLong()
            }
            JsonToken.BOOLEAN -> nextBoolean()
            else -> error("Unexpected download manifest token: ${peek()}")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun Any.obj(vararg required: String, optional: Set<String> = emptySet()): Map<String, Any> {
        val value = this as? Map<String, Any> ?: error("Expected a JSON object")
        require(required.all(value::containsKey) && value.keys.all { it in required || it in optional }) {
            "Missing or unknown download manifest fields; expected ${required.toList()}, got ${value.keys}"
        }
        return value
    }

    private fun <T> Any.items(transform: (Any) -> T): List<T> {
        val value = this as? List<*> ?: error("Expected a JSON array")
        require(value.isNotEmpty()) { "Empty download manifest list" }
        return Collections.unmodifiableList(value.map { transform(checkNotNull(it)) })
    }

    private fun Any.number() = this as? Long ?: error("Expected a JSON integer")
    private fun Any.text() = (this as? String)?.takeIf { it.isNotBlank() && it == it.trim() && it.none(Char::isISOControl) }
        ?: error("Expected a non-empty JSON string")
    private fun Map<String, Any>.text(key: String) = getValue(key).text()
    private fun Map<String, Any>.hash(key: String) = text(key).also { require(sha256.matches(it)) { "Invalid SHA-256: $key" } }
}

/** The only cleartext exception is a separately initiated, trusted publisher attempt. */
internal object DownloadTransport {
    const val PUBLISHER = "download.jimesarrice.cn"

    data class Attempt(val url: String, val pinnedHttpFallback: String? = null)

    fun attempts(source: MirrorSource, trusted: Boolean): List<Attempt> = buildList {
        add(Attempt(source.url))
        if (trusted) source.httpFallback?.let { add(Attempt(it, it)) }
    }

    fun uri(raw: String): URI = URI(raw).also {
        require(it.isAbsolute && it.host != null && it.rawUserInfo == null && it.rawFragment == null &&
            it.scheme in setOf("http", "https")) { "DOWNLOAD_TRANSPORT_REJECTED: 无效的 HTTP(S) 地址" }
    }

    suspend fun open(
        url: String,
        pinnedHttpFallback: String? = null,
        connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
        configure: (HttpURLConnection) -> Unit,
    ): HttpURLConnection {
        val first = uri(url)
        val allowCleartext = url == pinnedHttpFallback && first.scheme == "http" && first.host == PUBLISHER && first.port == -1
        var current = first
        repeat(6) {
            currentCoroutineContext().ensureActive()
            require(current.scheme == "https" || allowCleartext && current.host == PUBLISHER && current.port in listOf(-1, 80)) {
                "DOWNLOAD_TRANSPORT_REJECTED: 禁止未授权的明文下载"
            }
            val connection = connect(current.toURL())
            var keep = false
            try {
                connection.instanceFollowRedirects = false
                configure(connection)
                if (connection.responseCode in setOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                        ?: throw IOException("DOWNLOAD_REDIRECT_MISSING")
                    val next = uri(URL(current.toURL(), location).toString().substringBefore('#'))
                    require(current.scheme != "https" || next.scheme == "https") { "DOWNLOAD_HTTPS_DOWNGRADE_REJECTED" }
                    current = next
                } else {
                    keep = true
                    return connection
                }
            } finally {
                if (!keep) connection.disconnect()
            }
        }
        throw IOException("DOWNLOAD_TOO_MANY_REDIRECTS")
    }
}
