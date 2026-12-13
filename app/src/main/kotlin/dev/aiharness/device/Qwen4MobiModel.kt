package dev.aiharness.device

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import dev.aiharness.BuildConfig
import dev.aiharness.agent.OfficeEditTools
import java.io.File
import java.io.InputStream
import java.io.Reader
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal class Qwen4MobiModel(
    private val storage: () -> File,
    loadParts: () -> List<Part>,
) {
    constructor(context: Context) : this(
        { context.filesDir },
        { context.assets.open("qwen4-mobi-model.txt").bufferedReader().use(::readQwen4MobiParts) },
    )

    data class Part(val path: String, val bytes: Long, val digest: String)
    data class Source(val bytes: Long, val open: () -> InputStream)

    val parts by lazy(loadParts)
    val sizeBytes by lazy { parts.sumOf { it.bytes } }
    val storageDir get() = storage()
    val root get() = File(storageDir, DIRECTORY)
    val dense get() = File(root, DENSE)

    fun hasInstallDirectory() = Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)

    fun ready(): Boolean = runCatching {
        if (!hasInstallDirectory()) return false
        val marker = File(root, RECEIPT).toPath()
        val attrs = Files.readAttributes(marker, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        attrs.isRegularFile && attrs.size() <= 16_384 &&
            Files.newInputStream(marker, READ, NOFOLLOW_LINKS).bufferedReader().use { it.readText() } == stamp(root)
    }.getOrDefault(false)

    fun install(sources: Map<String, Source>, reserve: Long, checkActive: () -> Unit) {
        require(parts.all { part -> sources[part.path]?.bytes?.let { it <= 0 || it == part.bytes } == true }) {
            IMPORT_REQUIRED
        }
        checkInstallTarget()
        checkSpace(sizeBytes, reserve)
        checkActive()
        val stage = Files.createTempDirectory(storageDir.toPath(), ".qwen4-mobi-import-").toFile()
        try {
            val buffer = ByteArray(1024 * 1024)
            for (part in parts) {
                checkActive()
                val target = File(stage, part.path)
                target.parentFile?.mkdirs()
                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                sources.getValue(part.path).open().use { input ->
                    target.outputStream().use { output ->
                        while (true) {
                            checkActive()
                            val count = input.read(buffer)
                            if (count == -1) break
                            copied += count
                            check(copied <= part.bytes) { "文件大小不匹配：${part.path}" }
                            digest.update(buffer, 0, count)
                            checkActive()
                            output.write(buffer, 0, count)
                        }
                        checkActive()
                        output.fd.sync()
                    }
                }
                check(copied == part.bytes && digest.digest().toHex() == part.digest) {
                    "文件大小或 SHA-256 不匹配：${part.path}"
                }
            }
            publish(stage, checkActive)
        } finally {
            discardQwen4Tree(stage)
        }
    }

    fun checkInstallTarget() {
        check(!Files.exists(root.toPath(), NOFOLLOW_LINKS)) { "已有 Qwen4 模型目录，请先在模型管理中删除。" }
    }

    fun checkSpace(remaining: Long, reserve: Long) {
        val available = storageDir.usableSpace
        check(available >= remaining && available - remaining >= reserve) {
            "Qwen4 存储空间不足：仍需 ${formatBytes(remaining)}，预留 ${formatBytes(reserve)}，可用 ${formatBytes(available)}。"
        }
    }

    fun publish(stage: File, checkActive: () -> Unit) {
        checkActive()
        val receipt = stamp(stage).toByteArray()
        val stagingPath = stage.toPath()
        val marker = stagingPath.resolve(RECEIPT)
        val allowed = parts.map { stagingPath.resolve(it.path) }.toSet() +
            setOf(stagingPath, stagingPath.resolve("models"), stagingPath.resolve(EXPERTS), marker)
        Files.walk(stagingPath).use { paths ->
            check(paths.allMatch { it in allowed }) { "Qwen4 暂存目录包含清单以外的文件，请清理断点后重试。" }
        }
        // A cancelled publish can leave a receipt in the staging directory. Recreate it on retry.
        Files.deleteIfExists(marker)
        FileChannel.open(marker, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
            Channels.newOutputStream(channel).write(receipt)
            channel.force(true)
        }
        checkActive()
        checkInstallTarget()
        Files.move(stage.toPath(), root.toPath(), ATOMIC_MOVE)
    }

    fun delete(first: File): Boolean {
        if (first != dense || !hasInstallDirectory()) return false
        val trash = Files.createTempDirectory(storageDir.toPath(), ".qwen4-mobi-delete-").toFile()
        try {
            val moved = File(trash, DIRECTORY)
            Files.move(root.toPath(), moved.toPath(), ATOMIC_MOVE)
        } finally {
            discardQwen4Tree(trash)
        }
        return true
    }

    private fun stamp(dir: File): String {
        for (folder in listOf(dir, File(dir, "models"), File(dir, EXPERTS))) {
            check(Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS))
        }
        check(!Files.exists(File(dir, "models/runtime.json").toPath(), NOFOLLOW_LINKS))
        return parts.joinToString("\n") { part ->
            val attrs = Files.readAttributes(File(dir, part.path).toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(attrs.isRegularFile && attrs.size() == part.bytes)
            "${part.path} ${part.bytes} ${part.digest} ${attrs.lastModifiedTime()} ${attrs.fileKey()}"
        }
    }

    companion object {
        const val DIRECTORY = "qwen4-mobi-q2k-m2v10"
        const val DENSE = "models/qwen4-les-hexagon.gguf"
        const val EXPERTS = "experts-htp-tiled"
        const val NAME = "qwen4-les-hexagon.gguf"
        const val DISPLAY_NAME = "Qwen4-35B-A3B · MobiInfer Q2_K"
        const val STANDARD_CONTEXT = 32_768
        val CHAT_TOOLS: Set<String> = setOf(
            "doc_read", "doc_write", "doc_edit", "doc_export", "library_search",
            "pdf_merge", "pdf_split", "pdf_annotate", "pdf_form_fill",
            "web_search", "read_url", "calculate", "datetime", "translate", "file_list", "file_read",
        ) + OfficeEditTools.NAMES
        val contextLimit: Int get() = if (BuildConfig.QWEN4_CONTEXT_64K_EXPERIMENT) 65_536 else STANDARD_CONTEXT
        val contextLabel: String get() = if (BuildConfig.QWEN4_CONTEXT_64K_EXPERIMENT) "64K 实验档" else "$STANDARD_CONTEXT token"
        const val IMPORT_REQUIRED = "请导入 Qwen4-35B MobiInfer 模型目录，包含 models 和 experts-htp-tiled。"
        private const val RECEIPT = ".verified"
        private val family = Regex("qwen[\\s._-]*4", RegexOption.IGNORE_CASE)

        fun matchesFamily(name: String) = family.containsMatchIn(name)

        fun requireOther(file: File): String {
            require(!matchesFamily(file.name)) { IMPORT_REQUIRED }
            val arch = requireNotNull(otherArchitecture(file)) {
                "无法确认 GGUF 模型架构：文件头无效、不受支持或超出检测范围。"
            }
            require(!arch.startsWith("qwen4", ignoreCase = true)) { IMPORT_REQUIRED }
            return arch
        }

        fun otherArchitecture(file: File): String? =
            if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) ggufArchitecture(file) else null

        fun runtimeError(context: Context): String? {
            val info = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
            val advertised = if (Build.VERSION.SDK_INT >= 34) info.advertisedMem else 0L
            return if (hasRequiredRam(advertised, info.totalMem)) null else "Qwen4 MobiInfer 需要至少 16 GB 运行内存。"
        }

        // OEMs may omit advertisedMem or report totalMem (after hardware reservations).
        // In that case use the same 12/16 GB tier boundary as the app, without an upper cap.
        @JvmStatic
        fun hasRequiredRam(advertised: Long, total: Long): Boolean =
            if (advertised > 0L && advertised != total) advertised >= 16_000_000_000L
            else total >= (14L shl 30)
    }
}

internal fun readQwen4MobiParts(reader: Reader): List<Qwen4MobiModel.Part> {
    val expected = (0..39).map { "experts-htp-tiled/layer_${it.toString().padStart(3, '0')}.bin" }.toSet() +
        setOf("experts-htp-tiled/manifest.json", Qwen4MobiModel.DENSE, "models/Qwen4-35B-A3B-Dflash2-Q4_0.gguf")
    val row = Regex("([0-9a-f]{64}) ([1-9][0-9]*) ([A-Za-z0-9./_-]+)")
    val parts = reader.buffered().lineSequence().map { line ->
        val (digest, bytes, path) = checkNotNull(row.matchEntire(line)) { "Qwen4 模型清单格式有误。" }.destructured
        check(path in expected) { "Qwen4 模型清单包含未知路径：$path" }
        Qwen4MobiModel.Part(path, bytes.toLong(), digest)
    }.toList()
    check(parts.size == expected.size && parts.map { it.path }.toSet() == expected) { "Qwen4 模型清单缺失或重复。" }
    return parts
}

internal fun discardQwen4Tree(dir: File) {
    if (!Files.exists(dir.toPath(), NOFOLLOW_LINKS)) return
    Files.walk(dir.toPath()).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}

internal fun ByteArray.toHex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
