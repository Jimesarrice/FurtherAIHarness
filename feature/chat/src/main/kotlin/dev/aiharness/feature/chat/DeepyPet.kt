package dev.aiharness.feature.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.content.res.AssetManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.caverock.androidsvg.SVG
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.LocalReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// Deepy artwork from deepseek-pet-dsh by deepseek-whale-pet contributors (MIT).
// The original notice is packaged in assets/deepy/LICENSE.txt.
enum class DeepyStatus(internal val pose: String, internal val label: Int) {
    IDLE("idle", R.string.chat_pet_idle),
    WORKING("typing", R.string.chat_pet_working),
    WAITING("peek", R.string.chat_pet_waiting),
    COMPLETE("happy", R.string.chat_pet_complete),
    ERROR("alert", R.string.chat_pet_error),
}

@Composable
fun DeepyPet(
    status: DeepyStatus,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    taskProgress: ChatTaskProgress? = null,
) {
    val label = stringResource(status.label)
    val description = stringResource(R.string.chat_pet_description, label)
    val action = stringResource(if (expanded) R.string.chat_pet_collapse else R.string.chat_pet_expand)
    val assets = LocalContext.current.assets
    val art by produceState<ImageBitmap?>(null, assets, expanded, status.pose.takeUnless { expanded }) {
        value = null
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (expanded) assets.open("deepy/persona.webp").use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
                else renderMiniWhale(assets, status.pose)
            }.getOrNull()
        }
    }
    Column(
        modifier = modifier
            .alpha(0.8f)
            .semantics { contentDescription = description }
            .clickable(onClickLabel = action, role = Role.Button, onClick = onToggle)
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp, maxWidth = 168.dp)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (expanded) {
            val textColor = MaterialTheme.colorScheme.onSurface
            PersonaFrame(status, art)
            Text(label, Modifier.padding(bottom = 6.dp), color = textColor,
                style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
            if (taskProgress != null) {
                taskProgress.currentItem?.let { item ->
                    Text(item, maxLines = 2, overflow = TextOverflow.Ellipsis, color = textColor,
                        style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                }
                Text(
                    stringResource(R.string.chat_pet_task_progress, taskProgress.completed, taskProgress.total),
                    modifier = Modifier.padding(bottom = 6.dp),
                    color = textColor,
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            Canvas(Modifier.size(42.dp, 44.dp)) {
                val whale = art?.takeIf { it.width == MINI_WIDTH && it.height == MINI_HEIGHT } ?: return@Canvas
                val width = size.width.roundToInt().coerceAtLeast(1)
                val height = (size.width * MINI_HEIGHT / MINI_WIDTH).roundToInt().coerceAtLeast(1)
                drawImage(whale, dstOffset = IntOffset(0, ((size.height - height) / 2).roundToInt()),
                    dstSize = IntSize(width, height), filterQuality = FilterQuality.None)
            }
        }
    }
}

@Composable
private fun PersonaFrame(status: DeepyStatus, image: ImageBitmap?) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reducedMotion = LocalReducedMotion.current
    var frame by remember(status, reducedMotion) { mutableIntStateOf(0) }
    if (image != null && !reducedMotion) {
        LaunchedEffect(lifecycle, status, image) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    delay(333)
                    frame = (frame + 1) % PERSONA_FRAMES
                }
            }
        }
    }
    Canvas(Modifier.size(84.dp)) {
        val sheet = image?.takeIf { it.width == PERSONA_CELL * PERSONA_FRAMES && it.height == PERSONA_CELL * DeepyStatus.entries.size }
            ?: return@Canvas
        drawImage(
            sheet,
            srcOffset = IntOffset(frame * PERSONA_CELL, status.ordinal * PERSONA_CELL),
            srcSize = IntSize(PERSONA_CELL, PERSONA_CELL),
            dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
            filterQuality = FilterQuality.None,
        )
    }
}

private fun renderMiniWhale(assets: AssetManager, pose: String): ImageBitmap {
    val svg = assets.open("deepy/whale-mini-$pose.svg").bufferedReader().use { SVG.getFromString(it.readText()) }
    val bitmap = Bitmap.createBitmap(MINI_WIDTH, MINI_HEIGHT, Bitmap.Config.ARGB_8888)
    svg.setDocumentWidth(MINI_WIDTH.toFloat())
    svg.setDocumentHeight(MINI_HEIGHT.toFloat())
    svg.renderToCanvas(AndroidCanvas(bitmap))
    return bitmap.asImageBitmap()
}

private const val MINI_WIDTH = 152
private const val MINI_HEIGHT = 112
private const val PERSONA_CELL = 96
private const val PERSONA_FRAMES = 8
