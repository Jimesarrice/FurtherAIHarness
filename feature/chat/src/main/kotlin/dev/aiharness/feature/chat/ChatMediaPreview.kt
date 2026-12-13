package dev.aiharness.feature.chat

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.aiharness.core.engine.ChatMedia
import java.io.File
import kotlinx.coroutines.*

@Composable
internal fun ChatMediaPreview(media: ChatMedia) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isVideo = media.mimeType.startsWith("video/")
    val isPdf = media.mimeType == "application/pdf"
    val isImage = media.mimeType.startsWith("image/")
    val label = if (isVideo) "视频预览" else if (isPdf) "PDF 文档" else stringResource(R.string.chat_refine_image_preview)
    val unavailable = stringResource(R.string.chat_refine_media_unavailable)
    val exportFailed = stringResource(R.string.chat_refine_media_export_failed)
    val availability by produceState<MediaAvailability?>(null, media, context) {
        value = withContext(Dispatchers.IO) { MediaAvailability(resolveChatMediaFile(context, media.path)) }
    }
    val file = availability?.file
    var playing by remember(media) { mutableStateOf<File?>(null) }
    var exporting by remember(media) { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { directory ->
        if (directory == null) { exporting = false; return@rememberLauncherForActivityResult }
        scope.launch {
            try {
                val source = withContext(Dispatchers.IO) { requireNotNull(resolveChatMediaFile(context, media.path)) }
                exportChatMedia(context, directory, source, media.mimeType)
                Toast.makeText(context, "已导出 ${source.name}", Toast.LENGTH_SHORT).show()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                Toast.makeText(context, exportFailed, Toast.LENGTH_LONG).show()
            } finally { exporting = false }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
        if (!isImage) Text(label, style = MaterialTheme.typography.labelMedium)
        if (isImage) ChatImage(label, chatLocalPath(media.path)?.let { ChatImageSource.Local(it) })
        when {
            availability == null && !isImage -> LinearProgressIndicator(Modifier.fillMaxWidth())
            file == null && !isImage -> Text(unavailable, style = MaterialTheme.typography.bodySmall)
            file != null -> {
                if (isVideo) {
                    val poster by produceState<ImageBitmap?>(null, media.path) {
                        value = withContext(Dispatchers.IO) { videoPoster(file) }
                    }
                    poster?.let {
                        Image(it, "视频封面", Modifier.fillMaxWidth().heightIn(max = 240.dp), contentScale = ContentScale.Fit)
                    }
                } else if (isPdf) PdfCover(file)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (isVideo || isPdf) TextButton(onClick = {
                        scope.launch {
                            val current = withContext(Dispatchers.IO) { resolveChatMediaFile(context, media.path) }
                            if (current == null) {
                                Toast.makeText(context, unavailable, Toast.LENGTH_SHORT).show()
                            } else if (isVideo) playing = current else openPdf(context, current)
                        }
                    }) { Text(if (isVideo) "播放视频" else "打开") }
                    TextButton(enabled = !exporting, onClick = {
                        exporting = true
                        runCatching { export.launch(null) }.onFailure {
                            exporting = false
                            Toast.makeText(context, "无法打开目录选择器", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text(if (exporting) "导出中…" else "导出到目录") }
                }
            }
        }
    }
    playing?.let { ChatVideoPlayer(it) { playing = null } }
}

private data class MediaAvailability(val file: File?)

internal suspend fun exportChatMedia(context: Context, tree: Uri, source: File, mime: String) = withContext(Dispatchers.IO) {
    require(source.isFile && source.length() > 0) { "原文件不可访问" }
    val expected = source.length()
    val resolver = context.contentResolver
    val directory = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    val destination = DocumentsContract.createDocument(resolver, directory, mime, source.name) ?: error("目标目录不能创建文件")
    var completed = false
    try {
        val written = resolver.openOutputStream(destination, "w")?.use { output ->
            source.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    total += count
                }
                total
            }
        } ?: error("无法写入目标文件")
        check(written == expected) { "原文件在导出过程中发生变化" }
        completed = true
    } finally {
        if (!completed) runCatching { DocumentsContract.deleteDocument(resolver, destination) }
    }
}

@Composable
private fun PdfCover(file: File) {
    val cover by produceState<ImageBitmap?>(null, file.path) { value = withContext(Dispatchers.IO) { pdfFirstPage(file) } }
    val shown = cover
    if (shown != null) Image(shown, "PDF 首页", Modifier.fillMaxWidth().heightIn(max = 240.dp), contentScale = ContentScale.Fit)
    Text(file.name, style = MaterialTheme.typography.bodySmall, maxLines = 1)
}

private fun pdfFirstPage(file: File): ImageBitmap? = runCatching {
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        PdfRenderer(fd).use { renderer ->
            if (renderer.pageCount == 0) return@use null
            val page = renderer.openPage(0)
            try {
                val scale = minOf(4.0, 900.0 / maxOf(page.width, page.height))
                val bitmap = Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(android.graphics.Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap.asImageBitmap()
            } finally { page.close() }
        }
    }
}.getOrNull()

/** 工作区不在 FileProvider 共享目录内：先复制到 cache/outgoing，再交给系统 PDF 阅读器。 */
internal suspend fun openPdf(context: Context, source: File) {
    try {
        val copy = withContext(Dispatchers.IO) {
            require(source.isFile && source.length() in 1..(80L * 1024 * 1024)) { "文件不可访问或超过 80MiB" }
            val dir = File(context.cacheDir, "outgoing").apply { mkdirs() }
            dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 24 * 60 * 60_000L }?.forEach { it.delete() }
            File(dir, "${System.nanoTime()}-${source.name}").also { source.copyTo(it) }
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".files", copy)
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (error: CancellationException) {
        throw error
    } catch (error: android.content.ActivityNotFoundException) {
        Toast.makeText(context, "没有可打开 PDF 的应用，可用“导出到目录”取出文件", Toast.LENGTH_LONG).show()
    } catch (error: Exception) {
        Toast.makeText(context, "打开失败：${error.message.orEmpty()}", Toast.LENGTH_LONG).show()
    }
}

private fun videoPoster(file: File): ImageBitmap? = runCatching {
    if (Build.VERSION.SDK_INT < 27) return null
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.path)
        val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()?.coerceAtLeast(1) ?: 16
        val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()?.coerceAtLeast(1) ?: 9
        val scale = minOf(1.0, 640.0 / maxOf(width, height))
        retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, (width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))?.asImageBitmap()
    } finally { retriever.release() }
}.getOrNull()

@Composable
private fun ChatVideoPlayer(file: File, onClose: () -> Unit) {
    var error by remember(file.path) { mutableStateOf(false) }
    var player by remember(file.path) { mutableStateOf<VideoView?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { player?.pause() }
    Dialog(onDismissRequest = onClose) {
        Surface(shape = MaterialTheme.shapes.medium) {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                if (error) Text("此设备无法播放该视频，仍可导出原文件。", color = MaterialTheme.colorScheme.error)
                else AndroidView(
                    modifier = Modifier.fillMaxWidth().height(240.dp),
                    factory = { context ->
                        VideoView(context).apply {
                            player = this
                            setMediaController(MediaController(context).also { it.setAnchorView(this) })
                            setOnErrorListener { _, _, _ -> error = true; true }
                            setOnPreparedListener { start() }
                            setVideoPath(file.path)
                        }
                    },
                    onRelease = { it.stopPlayback(); if (player === it) player = null },
                )
                TextButton(onClick = onClose, modifier = Modifier.align(Alignment.End)) { Text("关闭") }
            }
        }
    }
}
