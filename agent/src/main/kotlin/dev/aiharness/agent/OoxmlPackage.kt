package dev.aiharness.agent

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** In-memory OOXML package (docx/xlsx/pptx). Part order and untouched bytes are preserved on write. */
class OoxmlPackage private constructor(private val parts: LinkedHashMap<String, ByteArray>) {
    fun names(): List<String> = parts.keys.toList()

    fun remove(name: String) {
        parts.remove(name)
    }

    internal fun bytes(name: String): ByteArray? = parts[name]

    fun text(name: String): String? = parts[name]?.toString(Charsets.UTF_8)

    fun put(name: String, xml: String) {
        require(name in parts) { "OOXML 缺少部件：$name" }
        parts[name] = xml.toByteArray(Charsets.UTF_8)
    }

    fun add(name: String, bytes: ByteArray) {
        require(name !in parts && !name.startsWith('/') && !name.contains("..")) { "不能新增 OOXML 部件：$name" }
        require(parts.size < MAX_ENTRIES) { "OOXML 条目超过 $MAX_ENTRIES 个" }
        require(parts.values.sumOf { it.size.toLong() } + bytes.size <= MAX_TOTAL_BYTES) { "OOXML 解压后超过 256MB" }
        parts[name] = bytes
    }

    fun toBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            parts.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    companion object {
        const val MAX_ENTRIES = 4096
        const val MAX_TOTAL_BYTES = 256L * 1024 * 1024
        const val CONTENT_TYPES = "[Content_Types].xml"

        fun read(bytes: ByteArray): OoxmlPackage {
            val parts = LinkedHashMap<String, ByteArray>()
            var total = 0L
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    require(!name.startsWith("/") && !name.contains("..")) { "OOXML 条目路径不安全：$name" }
                    if (entry.isDirectory) continue
                    require(parts.size < MAX_ENTRIES) { "OOXML 条目超过 $MAX_ENTRIES 个" }
                    val buffer = ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    while (true) {
                        val n = zip.read(chunk)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_TOTAL_BYTES) { "OOXML 解压后超过 256MB" }
                        buffer.write(chunk, 0, n)
                    }
                    parts[name] = buffer.toByteArray()
                }
            }
            require(CONTENT_TYPES in parts) { "不是有效的 OOXML 文件：缺少 $CONTENT_TYPES" }
            return OoxmlPackage(parts)
        }
    }
}
