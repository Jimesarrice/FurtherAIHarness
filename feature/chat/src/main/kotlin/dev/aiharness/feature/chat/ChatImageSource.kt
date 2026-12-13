package dev.aiharness.feature.chat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Base64
import android.util.Xml
import com.caverock.androidsvg.SVG
import dev.aiharness.agent.SafeFileSystem
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.StringReader
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser

internal sealed interface ChatImageSource {
    data class Local(val path: String) : ChatImageSource
    data class Remote(val url: HttpUrl) : ChatImageSource
    data class Inline(val payload: String, val svg: Boolean, val base64: Boolean) : ChatImageSource
}

private const val MAX_INLINE_BYTES = 1024 * 1024
private const val MAX_SVG_BYTES = 2 * 1024 * 1024
private const val MAX_RASTER_BYTES = 32 * 1024 * 1024
internal const val CHAT_THUMBNAIL_EDGE = 1024
internal const val CHAT_VIEWER_EDGE = 2048
private val inlineFormat = Regex("image/(png|jpeg|gif|webp|bmp|svg\\+xml)(;base64)?", RegexOption.IGNORE_CASE)

internal fun chatLocalPath(source: String): String? {
    if (source.length > 4096 || '\u0000' in source) return null
    val path = if (source.startsWith("file:", ignoreCase = true)) {
        runCatching { File(URI(source)).path }.getOrNull() ?: return null
    } else source
    if ('\u0000' in path || path.replace('\\', '/').split('/').any { it == ".." }) return null
    return File(path).takeIf { it.isAbsolute }?.path
}

/** Markdown may reference a path already exposed by this message's attachment or tool receipt. */
internal fun resolveMarkdownImage(source: String, localPaths: Set<String> = emptySet()): ChatImageSource? {
    chatLocalPath(source)?.let { path ->
        return if (localPaths.any { chatLocalPath(it) == path }) ChatImageSource.Local(path) else null
    }
    if (source.startsWith("data:", ignoreCase = true)) {
        val separator = source.indexOf(',')
        if (separator !in 6..40 || source.length - separator - 1 > 3 * MAX_INLINE_BYTES) return null
        val format = inlineFormat.matchEntire(source.substring(5, separator)) ?: return null
        val svg = format.groupValues[1].equals("svg+xml", ignoreCase = true)
        val base64 = format.groupValues[2].isNotEmpty()
        if (!svg && !base64) return null
        return ChatImageSource.Inline(source.substring(separator + 1), svg, base64)
    }
    if (source.length > 4096 || (!source.startsWith("https://", true) && !source.startsWith("http://", true))) return null
    return source.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
        ?.let { ChatImageSource.Remote(it.newBuilder().fragment(null).build()) }
}

/** Receipts still obey the same workspace boundary and current shared-storage permission. */
internal fun resolveChatMediaFile(context: Context, path: String): File? {
    val input = chatLocalPath(path)?.let(::File) ?: return null
    return runCatching {
        val cache = context.cacheDir.canonicalFile
        val workspace = File(context.filesDir.canonicalFile, "agent-files")
        val attachmentRoots = listOf(File(cache, "chat-attachments"), File(cache, "outgoing"))
            .filter { isPreviewRoot(it) }
        if (!isPreviewRoot(workspace)) return null

        fun resolve(roots: List<File>): File? {
            val fs = SafeFileSystem(workspace, writableRoots = { roots }, readOnlyRoots = { attachmentRoots })
            return runCatching {
                fs.resolve(input.path)
                // Resolve existing paths through the platform filesystem, including Windows links/junctions.
                val file = fs.resolve(input.toPath().toRealPath().toString())
                file.takeIf { it.isFile && it.length() > 0L }
            }.getOrNull()
        }
        resolve(emptyList()) ?: if (hasSharedMediaAccess(context)) {
            resolve(listOf(Environment.getExternalStorageDirectory()))
        } else null
    }.getOrNull()
}

private fun isPreviewRoot(directory: File): Boolean =
    directory.canonicalFile == directory && !Files.isSymbolicLink(directory.toPath()) &&
        (!directory.exists() || directory.toPath().toRealPath() == directory.toPath())

private fun hasSharedMediaAccess(context: Context): Boolean = if (Build.VERSION.SDK_INT >= 30) {
    Environment.isExternalStorageManager()
} else {
    context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
        context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
}

internal data class ChatImageSize(val width: Int, val height: Int)

internal fun fitChatImage(width: Int, height: Int, edge: Int): ChatImageSize {
    require(width > 0 && height > 0 && edge in 1..CHAT_VIEWER_EDGE)
    val scale = minOf(1.0, edge.toDouble() / maxOf(width, height))
    return ChatImageSize((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
}

private val imageHttp = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .callTimeout(15, TimeUnit.SECONDS)
    .build()

// Limit encoded buffers and native bitmap allocations when several messages enter the viewport.
private val imageDecoders = Semaphore(2)

internal suspend fun decodeChatImage(context: Context, source: ChatImageSource, edge: Int): Bitmap =
    withContext(Dispatchers.IO) {
        imageDecoders.withPermit {
            when (source) {
                is ChatImageSource.Local -> {
                    val file = requireNotNull(resolveChatMediaFile(context, source.path))
                    val svg = file.extension.equals("svg", ignoreCase = true)
                    val limit = if (svg) MAX_SVG_BYTES else MAX_RASTER_BYTES
                    require(file.length() in 1..limit.toLong())
                    file.inputStream().use { decodeChatImageBytes(it.readBounded(limit), svg, edge) }
                }
                is ChatImageSource.Inline -> {
                    val bytes = if (source.base64) Base64.decode(source.payload, Base64.DEFAULT)
                        else Uri.decode(source.payload).toByteArray(Charsets.UTF_8)
                    require(bytes.size in 1..MAX_INLINE_BYTES)
                    decodeChatImageBytes(bytes, source.svg, edge)
                }
                is ChatImageSource.Remote -> {
                    val request = Request.Builder().url(source.url).header("Accept", "image/*").build()
                    imageHttp.newCall(request).execute().use { response ->
                        check(response.isSuccessful)
                        val body = requireNotNull(response.body)
                        val type = body.contentType()
                        val svg = type?.subtype == "svg+xml" || source.url.encodedPath.endsWith(".svg", ignoreCase = true)
                        val limit = if (svg) MAX_SVG_BYTES else MAX_RASTER_BYTES
                        require(body.contentLength() <= limit)
                        decodeChatImageBytes(body.byteStream().readBounded(limit), svg, edge)
                    }
                }
            }
        }
    }

private fun InputStream.readBounded(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(count <= limit - output.size())
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

internal fun decodeChatImageBytes(bytes: ByteArray, svg: Boolean, edge: Int): Bitmap {
    require(edge in 1..CHAT_VIEWER_EDGE)
    if (svg) return decodeChatSvg(bytes, edge)
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val size = fitChatImage(info.size.width, info.size.height, edge)
            decoder.setTargetSize(size.width, size.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0)
    var sample = 1
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    while ((longest - 1) / sample + 1 > edge) sample *= 2
    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inSampleSize = sample }))
    val orientation = runCatching {
        ExifInterface(bytes.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val matrix = when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Matrix().apply { setScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_180 -> Matrix().apply { setRotate(180f) }
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> Matrix().apply { setScale(1f, -1f) }
        ExifInterface.ORIENTATION_TRANSPOSE -> Matrix().apply { setRotate(90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_90 -> Matrix().apply { setRotate(90f) }
        ExifInterface.ORIENTATION_TRANSVERSE -> Matrix().apply { setRotate(-90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_270 -> Matrix().apply { setRotate(-90f) }
        else -> return bitmap
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        .also { if (it !== bitmap) bitmap.recycle() }
}

private fun decodeChatSvg(bytes: ByteArray, edge: Int): Bitmap {
    require(bytes.size <= MAX_SVG_BYTES)
    val text = bytes.toString(Charsets.UTF_8)
    require(!text.contains("<!DOCTYPE", ignoreCase = true) && !text.contains("<!ENTITY", ignoreCase = true))
    // Embedded SVG raster images would otherwise bypass the bounded raster decoder.
    val parser = Xml.newPullParser()
    parser.setInput(StringReader(text))
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        if (parser.eventType == XmlPullParser.START_TAG) {
            require(parser.depth <= 64 && parser.name.substringAfterLast(':') != "image")
        }
    }
    val svg = SVG.getFromString(text)
    val viewBox = svg.documentViewBox
    fun valid(value: Float) = value.isFinite() && value > 0f
    val width = svg.documentWidth
    val height = svg.documentHeight
    val ratio = when {
        valid(width) && valid(height) -> width / height
        viewBox != null && valid(viewBox.width()) && valid(viewBox.height()) -> viewBox.width() / viewBox.height()
        else -> 1f
    }.takeIf(::valid) ?: 1f
    val longest = if (valid(width) && valid(height)) maxOf(width, height).coerceIn(1f, edge.toFloat()) else edge.toFloat()
    val bitmapWidth = (longest * minOf(1f, ratio)).roundToInt().coerceAtLeast(1)
    val bitmapHeight = (longest * minOf(1f, 1f / ratio)).roundToInt().coerceAtLeast(1)
    val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
    if (viewBox == null && valid(width) && valid(height)) svg.setDocumentViewBox(0f, 0f, width, height)
    svg.renderToCanvas(Canvas(bitmap), RectF(0f, 0f, bitmapWidth.toFloat(), bitmapHeight.toFloat()))
    return bitmap
}
