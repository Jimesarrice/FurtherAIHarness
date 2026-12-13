package dev.aiharness.engine.bmoe

import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** Only this immutable two-file release is supported. Filenames are also llama.cpp split keys. */
object Qwen4Model {
    const val REVISION = "0cf55b45d14d0748b18b60b317acef3f8acf6091"
    // Kept out of the legacy --models-dir and its LAN-visible model roots.
    const val ROOT_DIRECTORY = "qwen4-models"
    const val DIRECTORY = "qwen4-35b-ud-iq2-m-$REVISION"
    const val DISPLAY_NAME = "Qwen4-35B-A3B UD-IQ2_M"
    const val CONTEXT = 2048
    // 1,877,208,576 bytes of dense tensors across the pinned GGUF pair, rounded up.
    const val DENSE_MIB = 1791
    const val SERVER_SHA256 = "2922437067dce739211aaaeec22a093979488a2991ceaf0390e5852948cfbf30"

    val shards = listOf(
        ModelShard("Qwen4-35B-A3B-UD-IQ2_M-00001-of-00002.gguf", 15092736096L,
            "01099c649b59bf60a5560403b198c0b95267fa631393d108e8ad2580b130be38"),
        ModelShard("Qwen4-35B-A3B-UD-IQ2_M-00002-of-00002.gguf", 11520258240L,
            "419b93856e79a6f2338160d98d3b6b75042c57786af92c3010405b7b808dc4b4"),
    )
    val firstName get() = shards.first().name
    val totalBytes get() = shards.sumOf { it.bytes }
    val files = VerifiedModelPair(DIRECTORY, shards)
    const val IMPORT_REQUIRED = "Qwen4 仅支持指定的 UD-IQ2_M 双分片，请从设置同时导入两片。"
    private val family = Regex("qwen[\\s._-]*4", RegexOption.IGNORE_CASE)
    fun matchesFamily(name: String): Boolean = family.containsMatchIn(name)
    private fun architecture(file: File): String? =
        if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) ggufArchitecture(file) else null

    fun classification(file: File): GgufModelKind {
        if (matchesFamily(file.name)) return GgufModelKind.QWEN4
        val arch = architecture(file) ?: return GgufModelKind.UNVERIFIED
        return if (arch.startsWith("qwen4", ignoreCase = true)) GgufModelKind.QWEN4 else GgufModelKind.OTHER
    }

    /** Validate a single-file model and return its GGUF architecture without reopening it. */
    fun requireOther(file: File): String {
        require(!matchesFamily(file.name)) { IMPORT_REQUIRED }
        val arch = requireNotNull(architecture(file)) { "无法确认 GGUF 模型架构：文件头无效、不受支持或超出检测范围。" }
        require(!arch.startsWith("qwen4", ignoreCase = true)) { IMPORT_REQUIRED }
        return arch
    }
}

enum class GgufModelKind { QWEN4, OTHER, UNVERIFIED }

data class ModelShard(val name: String, val bytes: Long, val sha256: String)

/** Publish a checked pair with one same-filesystem directory rename. No shard is imported in place. */
class VerifiedModelPair internal constructor(private val directory: String, private val shards: List<ModelShard>) {
    data class Source(val name: String, val reportedBytes: Long, val open: () -> InputStream)
    data class Identity(val first: File, val receipt: String)
    data class Published(val first: File, val ready: Boolean)

    fun published(root: File): Published? {
        val dir = File(root, directory)
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return null
        return Published(File(dir, shards.first().name), identityAt(dir) != null)
    }

    fun ready(root: File): Identity? = identityAt(File(root, directory))

    fun requireFirst(root: File, first: File): Identity {
        val identity = ready(root)
        require(identity != null && first.absoluteFile == identity.first.absoluteFile) { Qwen4Model.IMPORT_REQUIRED }
        return identity
    }

    private fun identityAt(dir: File): Identity? = runCatching {
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return null
        val receipt = stamp(dir)
        val marker = File(dir, RECEIPT)
        if (!Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.length() > 4096 ||
            marker.readText() != receipt) return null
        Identity(File(dir, shards.first().name), receipt)
    }.getOrNull()

    /** Recheck content before a cold spawn. Reuse only if the current pair still matches its receipt. */
    internal fun verify(identity: Identity, checkActive: () -> Unit) {
        val dir = checkNotNull(identity.first.parentFile)
        for (part in shards) {
            File(dir, part.name).inputStream().use { input -> checkDigest(input, part, checkActive) }
        }
        check(identityAt(dir) == identity) { Qwen4Model.IMPORT_REQUIRED }
    }

    private fun stamp(dir: File): String = shards.joinToString("\n") { part ->
        val attrs = Files.readAttributes(File(dir, part.name).toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(attrs.isRegularFile && attrs.size() == part.bytes) { Qwen4Model.IMPORT_REQUIRED }
        "${part.name} ${part.bytes} ${part.sha256} ${attrs.lastModifiedTime()} ${attrs.fileKey()}"
    }

    @Synchronized
    fun import(root: File, sources: List<Source>, reserve: Long, checkActive: () -> Unit): Identity {
        require(sources.size == shards.size && sources.map { it.name }.toSet() == shards.map { it.name }.toSet()) {
            Qwen4Model.IMPORT_REQUIRED
        }
        val byName = sources.associateBy { it.name }
        shards.forEach { part ->
            val reported = byName.getValue(part.name).reportedBytes
            require(reported <= 0 || reported == part.bytes) { "分片大小不匹配：${part.name}" }
        }
        val dest = File(root, directory)
        check(!Files.exists(dest.toPath(), NOFOLLOW_LINKS) && shards.none { Files.exists(File(root, it.name).toPath(), NOFOLLOW_LINKS) }) {
            "已有同名模型或分片，未覆盖任何文件。"
        }
        discardAbandonedStages(root)
        check(root.usableSpace >= shards.sumOf { it.bytes } + reserve) { "存储空间不足，无法导入 Qwen4 两个分片。" }
        checkActive()
        val stage = Files.createTempDirectory(root.toPath(), ".qwen4-import-").toFile()
        try {
            for (part in shards) {
                checkActive()
                byName.getValue(part.name).open().use { input ->
                    File(stage, part.name).outputStream().use { output ->
                        checkDigest(input, part, checkActive) { bytes, n ->
                            checkActive() // A provider may return a read even after cancellation/close.
                            output.write(bytes, 0, n)
                        }
                        checkActive()
                        output.fd.sync()
                    }
                }
            }
            checkActive()
            val receipt = stamp(stage)
            File(stage, RECEIPT).outputStream().use { it.write(receipt.toByteArray()); it.fd.sync() }
            check(!Files.exists(dest.toPath(), NOFOLLOW_LINKS)) { "已有同名 Qwen4 模型。" }
            checkActive()
            Files.move(stage.toPath(), dest.toPath(), ATOMIC_MOVE)
            return Identity(File(dest, shards.first().name), receipt)
        } finally {
            // Only the files allocated by this transaction; never walk a source or published tree.
            discard(stage)
        }
    }

    @Synchronized
    fun delete(root: File, first: File): Boolean {
        val dir = File(root, directory)
        if (first.absoluteFile != File(dir, shards.first().name).absoluteFile ||
            !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return false
        // Unpublish both together, before removing any bytes. An interrupted delete is never selectable.
        val trash = Files.createTempDirectory(root.toPath(), ".qwen4-delete-").toFile()
        val group = File(trash, "group")
        return try {
            Files.move(dir.toPath(), group.toPath(), ATOMIC_MOVE)
            discard(group)
        } finally {
            trash.delete()
        }
    }

    private fun discard(dir: File): Boolean {
        if (!dir.exists()) return true
        shards.forEach { File(dir, it.name).delete() }
        File(dir, RECEIPT).delete()
        return dir.delete()
    }

    private fun discardAbandonedStages(root: File) {
        val known = shards.map { it.name }.toSet() + RECEIPT
        for (stage in root.listFiles().orEmpty()) {
            if (!Files.isDirectory(stage.toPath(), NOFOLLOW_LINKS)) continue
            when {
                IMPORT_STAGE.matches(stage.name) && stage.list()?.all { it in known } == true -> discard(stage)
                DELETE_STAGE.matches(stage.name) -> {
                    val group = File(stage, "group")
                    if (Files.isDirectory(group.toPath(), NOFOLLOW_LINKS) &&
                        group.list()?.all { it in known } == true) discard(group)
                    stage.delete() // empty only; do not walk unrelated content
                }
            }
        }
    }

    private companion object {
        const val RECEIPT = ".verified"
        val IMPORT_STAGE = Regex("\\.qwen4-import-[0-9]+")
        val DELETE_STAGE = Regex("\\.qwen4-delete-[0-9]+")
    }
}

private fun checkDigest(input: InputStream, part: ModelShard, checkActive: () -> Unit,
                        copy: (ByteArray, Int) -> Unit = { _, _ -> }) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(1024 * 1024)
    var copied = 0L
    while (true) {
        checkActive()
        val n = input.read(buffer)
        if (n < 0) break
        copied += n
        check(copied <= part.bytes) { "分片大小不匹配：${part.name}" }
        digest.update(buffer, 0, n)
        copy(buffer, n)
    }
    check(copied == part.bytes && digest.digest().hex() == part.sha256) { "分片大小或 SHA-256 校验失败：${part.name}" }
}

internal fun sha256(file: File): String = file.inputStream().use { input ->
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(1024 * 1024)
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
    }
    digest.digest().hex()
}

private fun ByteArray.hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

/** Inspect a bounded GGUF header and tensor directory, without traversing the tensor payload. */
private fun ggufArchitecture(file: File): String? = try {
    val length = file.length()
    val limit = minOf(length, 64L * 1024 * 1024)
    java.io.DataInputStream(file.inputStream().buffered(64 * 1024)).use { input ->
        var at = 0L
        fun take(n: Long) {
            if (n < 0 || n > limit - at) throw EOFException()
            at += n
        }
        fun rawInt(): Int { take(4); return input.readInt() }
        require(rawInt() == 0x47475546) // magic is always the ASCII bytes GGUF
        val version = rawInt()
        val little = Integer.reverseBytes(version) in 2..3
        require(little || version in 2..3)
        fun int() = rawInt().let { if (little) Integer.reverseBytes(it) else it }
        fun long(): Long {
            take(8)
            return input.readLong().let { if (little) java.lang.Long.reverseBytes(it) else it }
        }
        fun skip(n: Long) {
            take(n)
            var remaining = n
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                if (skipped > 0) remaining -= skipped
                else { input.readByte(); remaining-- }
            }
        }
        fun text(max: Int): String {
            val size = long()
            require(size in 1..max.toLong())
            take(size)
            return ByteArray(size.toInt()).also(input::readFully).decodeToString(throwOnInvalidSequence = true)
        }
        fun width(type: Int) = when (type) {
            0, 1, 7 -> 1L
            2, 3 -> 2L
            4, 5, 6 -> 4L
            10, 11, 12 -> 8L
            else -> error("Invalid GGUF type")
        }
        val tensors = long()
        val count = long()
        require(tensors in 1..65536 && count in 1..65536)
        var arch: String? = null
        var alignment = 32L
        val keys = HashSet<String>()
        repeat(count.toInt()) {
            val key = text(4096)
            require(keys.add(key))
            val type = int()
            when (key) {
                "general.architecture" -> {
                    require(type == 8)
                    arch = text(256).also { require(it.matches(Regex("[A-Za-z0-9_.-]+"))) }
                }
                "general.alignment" -> {
                    require(type == 4)
                    alignment = int().toLong()
                    require(alignment in 8..65536 && alignment and (alignment - 1) == 0L)
                }
                else -> when (type) {
                    8 -> skip(long())
                    9 -> {
                        val element = int()
                        val n = long()
                        require(n in 0..4_000_000)
                        if (element == 8) repeat(n.toInt()) { skip(long()) } else skip(n * width(element))
                    }
                    else -> skip(width(type))
                }
            }
        }
        var lastOffset = 0L
        val tensorNames = HashSet<String>()
        repeat(tensors.toInt()) {
            require(tensorNames.add(text(4096)))
            val dimensions = int()
            require(dimensions in 1..4)
            repeat(dimensions) { require(long() > 0) }
            require(int() >= 0) // do not gate legitimate new quantization IDs
            val offset = long()
            require(offset >= 0 && offset % alignment == 0L)
            lastOffset = maxOf(lastOffset, offset)
        }
        val dataOffset = (at + alignment - 1) / alignment * alignment
        require(lastOffset < length - dataOffset)
        arch
    }
} catch (_: Exception) {
    null
}
