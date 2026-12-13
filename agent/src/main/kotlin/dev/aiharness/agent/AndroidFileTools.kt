package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * DSH 文件工具（Read/Write/Glob/Grep）的 Android 安全移植：
 * 只在宿主给定的私有根目录内工作，拒绝 `..` 与符号链接逃逸，限制读写体积。
 */
class AndroidFileTools(
    private val root: File,
    /** 额外允许的只读目录（如聊天附件）；共享存储授权后由宿主作为可写根传入。 */
    private val readOnlyRoots: List<File> = emptyList(),
    private val approvedWritableRoots: List<File> = emptyList(),
) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val rootPath = root.canonicalFile
    private val writePolicy = SafeFileSystem(root, writableRoots = { approvedWritableRoots })
    private val roots: List<Pair<File, Boolean>> =
        (listOf(rootPath to true) +
            approvedWritableRoots.map { it.canonicalFile to true } +
            readOnlyRoots.map { it.canonicalFile to false })
            .distinctBy { it.first.path }

    val definitions: List<ToolDefinition> = listOf(read(), write(), list(), search(), viewImage())

    private fun read() = ToolDefinition(
        schema = ToolSchema(
            name = "file_read",
            description = "读取应用私有工作目录内的 UTF-8 文本文件（最多 20KB）。",
            parametersJson = """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}""",
        ),
        isReadOnly = true,
        isConcurrencySafe = true,
        executor = ToolExecutor { args ->
            val path = arg(args, "path")?.takeIf { it.isNotBlank() }
                ?: return@ToolExecutor ToolResult("缺少 path", isError = true)
            val (target, _) = resolve(path) ?: return@ToolExecutor denied()
            if (!target.isFile) return@ToolExecutor ToolResult("文件不存在：${target.name}", isError = true)
            val bytes = target.readBytes()
            if (bytes.size > 20_000) {
                ToolResult(bytes.copyOf(20_000).toString(Charsets.UTF_8) + "\n…（已截断）")
            } else {
                ToolResult(bytes.toString(Charsets.UTF_8))
            }
        },
    )

    private fun write() = ToolDefinition(
        schema = ToolSchema(
            name = "file_write",
            description = "在应用私有工作目录写入 UTF-8 文本文件（最多 1MB），需要用户审批。",
            parametersJson = """{"type":"object","properties":{"path":{"type":"string"},"content":{"type":"string"}},"required":["path","content"]}""",
        ),
        isReadOnly = false,
        executor = ToolExecutor { args ->
            val path = arg(args, "path")?.takeIf { it.isNotBlank() }
                ?: return@ToolExecutor ToolResult("缺少 path", isError = true)
            val (_, writable) = resolve(path) ?: return@ToolExecutor denied()
            if (!writable) return@ToolExecutor ToolResult("该目录为只读授权，不能写入", isError = true)
            val target = try { writePolicy.mutable(path.trim()) }
            catch (e: IllegalArgumentException) { return@ToolExecutor ToolResult(e.message ?: "不可写入该路径", isError = true) }
            val content = arg(args, "content") ?: return@ToolExecutor ToolResult("缺少 content", isError = true)
            if (content.length > 1_000_000) return@ToolExecutor ToolResult("内容超过 1MB", isError = true)
            target.parentFile?.mkdirs()
            target.writeText(content)
            ToolResult("已写入 ${target.relativeTo(rootPath).path}（${content.length} 字符）")
        },
    )

    private fun list() = ToolDefinition(
        schema = ToolSchema(
            name = "file_list",
            description = "列出应用私有工作目录（或子目录）中的文件与大小。",
            parametersJson = """{"type":"object","properties":{"path":{"type":"string"}}}""",
        ),
        isReadOnly = true,
        isConcurrencySafe = true,
        executor = ToolExecutor { args ->
            val (dir, _) = resolve(arg(args, "path").orEmpty()) ?: return@ToolExecutor denied()
            if (!dir.isDirectory) return@ToolExecutor ToolResult("目录不存在：${dir.name}", isError = true)
            val lines = dir.listFiles().orEmpty().sortedBy { it.name }.take(200).map { f ->
                val kind = if (f.isDirectory) "dir " else "file"
                "$kind ${f.name} ${if (f.isFile) f.length() else 0}"
            }
            ToolResult(lines.joinToString("\n").ifBlank { "（空目录）" })
        },
    )

    private fun search() = ToolDefinition(
        schema = ToolSchema(
            name = "file_search",
            description = "在应用私有工作目录内按文本/正则搜索，返回文件、行号与匹配行（最多 50 条）。",
            parametersJson = """{"type":"object","properties":{"query":{"type":"string"},"path":{"type":"string"}},"required":["query"]}""",
        ),
        isReadOnly = true,
        isConcurrencySafe = true,
        executor = ToolExecutor { args ->
            val query = arg(args, "query")?.takeIf { it.isNotBlank() }
                ?: return@ToolExecutor ToolResult("缺少 query", isError = true)
            val (dir, _) = resolve(arg(args, "path").orEmpty()) ?: return@ToolExecutor denied()
            val regex = runCatching { Regex(query) }.getOrElse { Regex(Regex.escape(query)) }
            val hits = ArrayList<String>()
            dir.walkTopDown().onEnter { !it.name.startsWith(".") }.forEach { file ->
                if (hits.size >= 50 || !file.isFile || file.length() > 512_000) return@forEach
                runCatching {
                    file.useLines { lines ->
                        lines.forEachIndexed { index, line ->
                            if (hits.size < 50 && regex.containsMatchIn(line)) {
                                hits += "${file.relativeTo(rootPath).path}:${index + 1}: ${line.take(200)}"
                            }
                        }
                    }
                }
            }
            ToolResult(if (hits.isEmpty()) "未找到匹配" else hits.joinToString("\n"))
        },
    )

    private fun viewImage() = ToolDefinition(
        schema = ToolSchema(
            name = "view_image",
            description = "查看工作目录或附件目录中的图片（PNG/JPEG/GIF/WebP/SVG），返回尺寸、SVG 文本与颜色摘要，并在聊天中显示预览。",
            parametersJson = """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}""",
        ),
        isReadOnly = true,
        isConcurrencySafe = true,
        executor = ToolExecutor { args ->
            val path = arg(args, "path")?.takeIf { it.isNotBlank() }
                ?: return@ToolExecutor ToolResult("缺少 path", isError = true)
            val (target, _) = resolve(path) ?: return@ToolExecutor denied()
            if (!target.isFile) return@ToolExecutor ToolResult("图片不存在：${target.name}", isError = true)
            if (target.length() > 20L * 1024 * 1024) {
                return@ToolExecutor ToolResult("图片超过 20MB，无法查看", isError = true)
            }
            runCatching {
                val bytes = target.readBytes()
                val isSvg = target.extension.equals("svg", ignoreCase = true) ||
                    bytes.copyOfRange(0, minOf(bytes.size, 512)).toString(Charsets.UTF_8)
                        .contains("<svg", ignoreCase = true)
                val summary = if (isSvg) {
                    svgSummary(bytes.toString(Charsets.UTF_8))
                } else {
                    val size = imageDimensions(bytes)
                    buildString {
                        append("类型：").append(imageFormat(target.name, bytes)).append('\n')
                        if (size != null) {
                            append("尺寸：").append(size.first).append('×').append(size.second).append('\n')
                        } else {
                            append("尺寸：未识别\n")
                        }
                        append("大小：").append(target.length()).append(" B\n")
                    }
                }
                val preview = "![${target.name}](${target.toURI()})"
                ToolResult(summary + "\n预览：\n" + preview)
            }.getOrElse { e -> ToolResult("读取图片失败：${e.message ?: e.toString()}", isError = true) }
        },
    )

    private fun svgSummary(text: String): String = buildString {
        val svgTag = Regex("""<svg\b([^>]*)>""", RegexOption.IGNORE_CASE).find(text)
        val attrs = svgTag?.groupValues?.get(1).orEmpty()
        append("类型：SVG\n")
        val width = attr(attrs, "width")
        val height = attr(attrs, "height")
        val viewBox = attr(attrs, "viewBox")
        if (width != null || height != null) {
            append("尺寸：").append(width ?: "?").append('×').append(height ?: "?").append('\n')
        }
        if (viewBox != null) append("viewBox：").append(viewBox).append('\n')
        Regex("""<title\b[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(text)?.groupValues?.get(1)?.let { append("标题：").append(cleanSvgText(it)).append('\n') }
        Regex("""<desc\b[^>]*>(.*?)</desc>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(text)?.groupValues?.get(1)?.let { append("描述：").append(cleanSvgText(it)).append('\n') }

        val elements = listOf("path", "rect", "circle", "ellipse", "line", "polygon", "polyline", "text", "image", "use", "g")
            .mapNotNull { name ->
                val count = Regex("""<$name\b""", RegexOption.IGNORE_CASE).findAll(text).count()
                if (count > 0) "$name $count" else null
            }
        if (elements.isNotEmpty()) append("元素：").append(elements.joinToString("、")).append('\n')

        val labels = Regex(
            """<text\b[^>]*>(.*?)</text>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ).findAll(text).map { cleanSvgText(it.groupValues[1]) }.filter { it.isNotBlank() }.distinct().take(8).toList()
        if (labels.isNotEmpty()) append("文本：").append(labels.joinToString(" | ")).append('\n')

        val colors = Regex(
            """(?:fill|stroke|stop-color)\s*[:=]\s*["']?(#[0-9a-fA-F]{3,8}|rgb\([^)]*\)|[a-zA-Z]+)""",
            RegexOption.IGNORE_CASE,
        ).findAll(text).map { it.groupValues[1] }
            .filterNot { it.equals("none", true) || it.equals("currentColor", true) || it.equals("transparent", true) }
            .distinct().take(10).toList()
        if (colors.isNotEmpty()) append("颜色：").append(colors.joinToString("、")).append('\n')
    }

    private fun attr(attrs: String, name: String): String? =
        Regex("""\b$name\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(attrs)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    private fun cleanSvgText(value: String): String {
        val stripped = value.replace(Regex("<[^>]+>"), " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace(Regex("\\s+"), " ")
            .trim()
        return stripped.take(120)
    }

    private fun imageFormat(name: String, bytes: ByteArray): String {
        if (bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()) return "PNG"
        if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) return "JPEG"
        if (bytes.size >= 6 && bytes.copyOfRange(0, 3).toString(Charsets.US_ASCII) == "GIF") return "GIF"
        if (bytes.size >= 12 && bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
            bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP"
        ) {
            return "WebP"
        }
        return name.substringAfterLast('.', "未知").uppercase()
    }

    private fun imageDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size >= 24 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()) {
            return readIntBe(bytes, 16) to readIntBe(bytes, 20)
        }
        if (bytes.size >= 10 && bytes.copyOfRange(0, 3).toString(Charsets.US_ASCII) == "GIF") {
            return (bytes[6].toInt() and 0xFF or ((bytes[7].toInt() and 0xFF) shl 8)) to
                (bytes[8].toInt() and 0xFF or ((bytes[9].toInt() and 0xFF) shl 8))
        }
        if (bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            var i = 2
            while (i + 9 < bytes.size) {
                if (bytes[i] != 0xFF.toByte()) {
                    i++
                    continue
                }
                val marker = bytes[i + 1].toInt() and 0xFF
                if (marker == 0xD8 || marker == 0xD9 || marker in 0xD0..0xD7) {
                    i += 2
                    continue
                }
                val length = ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
                if (length < 2) break
                if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                    return readIntBe(bytes, i + 7) to readIntBe(bytes, i + 5)
                }
                i += 2 + length
            }
        }
        if (bytes.size >= 30 && bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
            bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP"
        ) {
            val chunk = bytes.copyOfRange(12, 16).toString(Charsets.US_ASCII)
            if (chunk == "VP8X") {
                return 1 + readIntLe24(bytes, 24) to 1 + readIntLe24(bytes, 27)
            }
            if (chunk == "VP8 ") {
                return (readIntLe16(bytes, 26) and 0x3FFF) to (readIntLe16(bytes, 28) and 0x3FFF)
            }
            if (chunk == "VP8L" && bytes.size >= 25) {
                val bits = bytes[21].toInt() and 0xFF or
                    ((bytes[22].toInt() and 0xFF) shl 8) or
                    ((bytes[23].toInt() and 0xFF) shl 16) or
                    ((bytes[24].toInt() and 0xFF) shl 24)
                return ((bits and 0x3FFF) + 1) to (((bits shr 14) and 0x3FFF) + 1)
            }
        }
        return null
    }

    private fun readIntBe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun readIntLe16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readIntLe24(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)

    private fun arg(args: String, key: String): String? = runCatching {
        json.parseToJsonElement(args).jsonObject[key]?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    private fun resolve(path: String): Pair<File, Boolean>? {
        val raw = path.trim()
        val candidate = if (raw.startsWith("/") || File(raw).isAbsolute) {
            File(raw).canonicalFile
        } else {
            File(rootPath, raw.trimStart('/', '\\')).canonicalFile
        }
        val root = roots.firstOrNull { (dir, _) ->
            candidate.path == dir.path || candidate.path.startsWith(dir.path + File.separator)
        } ?: return null
        return candidate to root.second
    }

    private fun denied() = ToolResult("路径越界：只能访问应用私有工作目录", isError = true)
}
