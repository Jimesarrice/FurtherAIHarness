package dev.aiharness.feature.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.aiharness.core.ui.theme.LocalReducedMotion
import kotlinx.coroutines.CancellationException

@Composable
internal fun ChatAttachmentImage(alt: String, path: String, modifier: Modifier = Modifier) {
    ChatImage(alt, chatLocalPath(path)?.let { ChatImageSource.Local(it) }, modifier, maxHeight = 140.dp)
}

@Composable
internal fun ChatImage(
    alt: String,
    source: ChatImageSource?,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 360.dp,
) {
    key(source) { ChatImageContent(alt, source, modifier, maxHeight) }
}

@Composable
private fun ChatImageContent(alt: String, source: ChatImageSource?, modifier: Modifier, maxHeight: Dp) {
    val label = alt.ifBlank { stringResource(R.string.chat_image) }
    if (source == null) {
        ImageNotice(stringResource(R.string.chat_refine_image_unavailable), modifier)
        return
    }
    var enabled by remember { mutableStateOf(source !is ChatImageSource.Remote) }
    var retry by remember { mutableIntStateOf(0) }
    if (!enabled && source is ChatImageSource.Remote) {
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.chat_refine_image_external, source.url.host),
                modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { enabled = true }) { Text(stringResource(R.string.chat_refine_image_load)) }
        }
        return
    }

    val state = imageState(source, CHAT_THUMBNAIL_EDGE, retry)
    var viewer by remember { mutableStateOf(false) }
    when (state) {
        ImageState.Loading -> ImageLoading(modifier.fillMaxWidth())
        ImageState.Failed -> ImageNotice(stringResource(R.string.chat_refine_image_failed), modifier) { retry++ }
        is ImageState.Ready -> {
            val openLabel = stringResource(R.string.chat_refine_image_open)
            val ratio = state.image.width.toFloat() / state.image.height
            BoxWithConstraints(modifier) {
                val width = minOf(maxWidth, maxHeight * ratio).coerceAtLeast(1.dp)
                val height = (width / ratio).coerceIn(1.dp, maxHeight)
                Image(
                    bitmap = state.image,
                    contentDescription = label,
                    modifier = Modifier.width(width).height(height).clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button, onClickLabel = openLabel) { viewer = true },
                    contentScale = ContentScale.Fit,
                )
            }
            if (viewer) ImageViewer(label, source, state.image) { viewer = false }
        }
    }
}

private sealed interface ImageState {
    data object Loading : ImageState
    data object Failed : ImageState
    data class Ready(val image: ImageBitmap) : ImageState
}

@Composable
private fun imageState(source: ChatImageSource, edge: Int, retry: Int = 0): ImageState = key(source, edge, retry) {
    val context = LocalContext.current
    val state by produceState<ImageState>(ImageState.Loading, context) {
        value = try {
            ImageState.Ready(decodeChatImage(context, source, edge).asImageBitmap())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ImageState.Failed
        }
    }
    state
}

@Composable
private fun ImageLoading(modifier: Modifier) {
    Box(modifier.heightIn(min = 56.dp), contentAlignment = Alignment.CenterStart) {
        if (LocalReducedMotion.current) Text(stringResource(R.string.chat_refine_image_loading), style = MaterialTheme.typography.bodySmall)
        else CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
    }
}

@Composable
private fun ImageNotice(message: String, modifier: Modifier, onRetry: (() -> Unit)? = null) {
    Row(modifier.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (onRetry != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_refine_image_retry)) }
    }
}

@Composable
private fun ImageViewer(label: String, source: ChatImageSource, thumbnail: ImageBitmap, onDismiss: () -> Unit) {
    // Keep the already loaded remote image in the viewer without sending a second request.
    val full = if (source is ChatImageSource.Remote) null else imageState(source, CHAT_VIEWER_EDGE)
    val image = (full as? ImageState.Ready)?.image ?: thumbnail
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color.Black)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
                val zoom = stringResource(if (scale > 1f) R.string.chat_refine_image_reset else R.string.chat_refine_image_zoom)
                TextButton(onClick = { scale = if (scale > 1f) 1f else 2f; offset = Offset.Zero }) {
                    Text(zoom, color = Color.White)
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.chat_image_close), color = Color.White) }
            }
            Image(
                bitmap = image,
                contentDescription = label,
                modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds()
                    .pointerInput(label) {
                        detectTapGestures(onDoubleTap = { scale = if (scale > 1f) 1f else 2f; offset = Offset.Zero })
                    }
                    .pointerInput(image.width, image.height) {
                        detectTransformGestures { centroid, pan, zoom, _ ->
                            val next = (scale * zoom).coerceIn(1f, 5f)
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val nextOffset = (offset - (centroid - center)) * (next / scale) + (centroid - center) + pan
                            val fit = minOf(size.width.toFloat() / image.width, size.height.toFloat() / image.height)
                            val xLimit = ((image.width * fit * next - size.width) / 2f).coerceAtLeast(0f)
                            val yLimit = ((image.height * fit * next - size.height) / 2f).coerceAtLeast(0f)
                            scale = next
                            offset = Offset(nextOffset.x.coerceIn(-xLimit, xLimit), nextOffset.y.coerceIn(-yLimit, yLimit))
                        }
                    }
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
                contentScale = ContentScale.Fit,
            )
            if (full == ImageState.Failed) {
                Text(stringResource(R.string.chat_refine_image_preview_only), color = Color.White, modifier = Modifier.padding(12.dp))
            }
        }
    }
}
