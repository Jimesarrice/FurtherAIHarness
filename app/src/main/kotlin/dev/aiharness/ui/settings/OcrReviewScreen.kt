package dev.aiharness.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.ui.R
import kotlin.math.min

@Composable
internal fun OcrReviewScreen(model: OcrReviewViewModel = hiltViewModel()) {
    val state by model.state.collectAsStateWithLifecycle()
    val review = state.review
    val context = LocalContext.current
    val clipLabel = stringResource(R.string.settings_ocr_title)
    val copy: (String) -> Unit = { text ->
        val clip = ClipData.newPlainText(clipLabel, text)
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.busy) item {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick = model::cancel) { Text(stringResource(R.string.ocr_cancel)) }
        }
        state.error?.let { code -> item { Text(ocrErrorMessage(code), color = MaterialTheme.colorScheme.error) } }
        if (review == null) {
            item {
                Text(stringResource(R.string.ocr_pick), style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (engine in listOf("auto", "paddle", "mlkit")) {
                        FilterChip(selected = state.engine == engine, enabled = !state.busy,
                            onClick = { model.engine(engine) }, label = { Text(ocrEngineLabel(engine)) })
                    }
                }
                if (state.folder != ".") {
                    Text(state.folder, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = model::up, enabled = !state.busy) { Text(stringResource(R.string.ocr_up)) }
                }
                if (state.entries.isEmpty() && !state.busy) Text(stringResource(R.string.ocr_empty_folder))
                TextButton(onClick = { model.browse() }, enabled = !state.busy) { Text(stringResource(R.string.ocr_refresh)) }
            }
            items(state.entries, key = { it.path }) { entry ->
                ListItem(headlineContent = { Text(entry.name) },
                    supportingContent = if (entry.directory) ({ Text(stringResource(R.string.ocr_folder)) }) else null,
                    modifier = Modifier.clickable(enabled = !state.busy) {
                        if (entry.directory) model.browse(entry.path) else model.recognize(entry)
                    })
            }
        } else {
            item {
                Text(review.name, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.ocr_route_time, ocrEngineLabel(review.recognition.route), review.elapsedMs))
                review.recognition.reasonCode?.let { Text(stringResource(R.string.ocr_fallback, ocrErrorMessage(it))) }
                if (review.recognition.truncated) Text(stringResource(R.string.ocr_truncated))
            }
            item { OcrPreview(review, model::select) }
            item {
                Row {
                    TextButton(onClick = model::clearReview) { Text(stringResource(R.string.ocr_pick_other)) }
                    TextButton(onClick = { copy(review.pageText) }, enabled = review.edits.isNotEmpty()) {
                        Text(stringResource(R.string.ocr_copy_page))
                    }
                }
                Text(stringResource(if (review.edits.isEmpty()) R.string.ocr_no_text else R.string.ocr_edit_hint),
                    style = MaterialTheme.typography.bodySmall)
            }
            itemsIndexed(review.edits) { index, text ->
                val lineTitle = stringResource(R.string.ocr_line, index + 1)
                HorizontalDivider()
                if (review.selected == index) {
                    OutlinedTextField(text, { model.edit(index, it) }, label = { Text(lineTitle) },
                        modifier = Modifier.fillMaxWidth())
                    TextButton(onClick = { copy(text) }) { Text(stringResource(R.string.ocr_copy_line)) }
                } else {
                    ListItem(headlineContent = { Text(text) }, supportingContent = { Text(lineTitle) },
                        modifier = Modifier.clickable { model.select(index) })
                }
            }
        }
    }
}

/** Preview and hit test use the same aspect-fit transform, including letterboxing. */
@Composable
private fun OcrPreview(review: OcrReview, select: (Int) -> Unit) {
    val bitmap = review.preview
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    val surface = MaterialTheme.colorScheme.surfaceVariant
    val accent = MaterialTheme.colorScheme.primary
    val contrast = MaterialTheme.colorScheme.onPrimary
    fun projection(width: Float, height: Float): Pair<Float, Offset> {
        val scale = min(width / bitmap.width, height / bitmap.height)
        return scale to Offset((width - bitmap.width * scale) / 2f, (height - bitmap.height * scale) / 2f)
    }
    Box(Modifier.fillMaxWidth().height(300.dp).background(surface)) {
        Image(image, stringResource(R.string.ocr_preview), Modifier.matchParentSize(), contentScale = ContentScale.Fit)
        Canvas(Modifier.matchParentSize().pointerInput(review.recognition) {
            detectTapGestures { point ->
                val (scale, offset) = projection(size.width.toFloat(), size.height.toFloat())
                val x = (point.x - offset.x) / scale
                val y = (point.y - offset.y) / scale
                review.recognition.lines.withIndex().filter { (_, line) ->
                    line.box?.let { x in it.left..it.right && y in it.top..it.bottom } == true
                }.minByOrNull { (_, line) -> line.box!!.let { (it.right - it.left) * (it.bottom - it.top) } }
                    ?.let { select(it.index) }
            }
        }) {
            val (scale, offset) = projection(size.width, size.height)
            review.recognition.lines.forEachIndexed { index, line ->
                val box = line.box ?: return@forEachIndexed
                val top = offset + Offset(box.left * scale, box.top * scale)
                val size = Size((box.right - box.left) * scale, (box.bottom - box.top) * scale)
                val selected = index == review.selected
                drawRect(contrast, top, size, style = Stroke(if (selected) 5.dp.toPx() else 2.dp.toPx()))
                drawRect(accent, top, size, style = Stroke(if (selected) 3.dp.toPx() else 1.dp.toPx()))
            }
        }
    }
}

@Composable
private fun ocrEngineLabel(engine: String): String = when (engine) {
    "paddle" -> "PP-OCRv5"
    "mlkit" -> "ML Kit"
    else -> stringResource(R.string.ocr_auto)
}

@Composable
internal fun ocrErrorMessage(code: String): String = stringResource(when (code) {
    "OCR_BUSY" -> R.string.ocr_busy
    "OCR_INVALID_IMAGE", "OCR_WORKSPACE_IMAGE_REQUIRED" -> R.string.ocr_bad_image
    "OCR_MODEL_NOT_READY" -> R.string.ocr_model_missing
    "OCR_MODEL_LOAD_FAILED" -> R.string.ocr_model_load_failed
    "OCR_FOLDER_UNAVAILABLE" -> R.string.ocr_folder_unavailable
    else -> R.string.ocr_failed
})
