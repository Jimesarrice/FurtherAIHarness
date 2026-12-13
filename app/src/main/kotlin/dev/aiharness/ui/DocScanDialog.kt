package dev.aiharness.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.annotation.StringRes
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.R
import dev.aiharness.core.ui.components.ConfirmationHapticEffect
import dev.aiharness.device.DocScanBroker
import dev.aiharness.device.ScanEnhance
import dev.aiharness.device.ScanPoint
import dev.aiharness.device.ScanPreviewTransform
import dev.aiharness.device.ScanQuad
import javax.inject.Inject

@HiltViewModel
class DocScanViewModel @Inject constructor(val broker: DocScanBroker) : ViewModel()

@Composable
internal fun DocScanDialog(sessionId: String, viewModel: DocScanViewModel = hiltViewModel()) {
    val broker = viewModel.broker
    val request by broker.request.collectAsStateWithLifecycle()
    var started by remember(broker, sessionId) { mutableStateOf(false) }
    DisposableEffect(broker, sessionId) { onDispose { broker.detachUi(sessionId) } }
    LifecycleStartEffect(broker, sessionId) {
        started = true
        broker.startUi(sessionId)
        onStopOrDispose { started = false; broker.stopUi(sessionId) }
    }
    if (!started) return
    val current = request?.takeIf { it.sessionId == sessionId } ?: return
    ConfirmationHapticEffect(current.id)
    key(current.id) {
        ReviewScanPage(current, { broker.respond(current.id, null) }, { broker.respond(current.id, it) })
    }
}

@Composable
internal fun ReviewScanPage(
    request: DocScanBroker.Request,
    cancel: () -> Unit,
    submit: (DocScanBroker.Choice) -> Unit,
    @StringRes finishLabel: Int = R.string.doc_scan_finish,
) {
    // This small preview is independently owned by Compose; the worker can recycle its bitmap at any time.
    val image = remember(request.id) {
        BitmapFactory.decodeByteArray(request.previewJpeg, 0, request.previewJpeg.size)?.asImageBitmap()
    }
    var quad by remember { mutableStateOf(request.quad) }
    var enhance by remember { mutableStateOf(request.enhance) }
    val valid = quad.valid(request.width, request.height)
    val choose = { action: DocScanBroker.Action -> submit(DocScanBroker.Choice(action, quad, enhance)) }

    Dialog(onDismissRequest = cancel, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.doc_scan_title, request.page), style = MaterialTheme.typography.titleLarge)
                val hint = when {
                    image == null -> if (request.camera) R.string.doc_scan_preview_failed else R.string.doc_scan_image_preview_failed
                    !valid -> R.string.doc_scan_corners_invalid
                    request.fallback -> R.string.doc_scan_corners_fallback
                    else -> R.string.doc_scan_corners
                }
                Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium,
                    color = if (!valid || image == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                Box(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF181C22)).padding(14.dp)) {
                    if (image != null) {
                        Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                        Canvas(Modifier.fillMaxSize().pointerInput(request.id) {
                            val transform = ScanPreviewTransform(request.width, request.height, size.width.toFloat(), size.height.toFloat())
                            var corner: Int? = null
                            var position = Offset.Zero
                            detectDragGestures(
                                onDragStart = { touch ->
                                    val points = quad.points.map(transform::toScreen)
                                    corner = points.indices.minByOrNull {
                                        (Offset(points[it].x, points[it].y) - touch).getDistance()
                                    }?.takeIf { (Offset(points[it].x, points[it].y) - touch).getDistance() <= 36.dp.toPx() }
                                    corner?.let { position = Offset(points[it].x, points[it].y) }
                                },
                                onDragEnd = { corner = null },
                                onDragCancel = { corner = null },
                            ) { change, delta ->
                                corner?.let { index ->
                                    change.consume()
                                    position += delta
                                    val point = transform.toImage(ScanPoint(position.x, position.y))
                                    quad = ScanQuad(quad.points.toMutableList().also { it[index] = point })
                                    val screen = transform.toScreen(point)
                                    position = Offset(screen.x, screen.y)
                                }
                            }
                        }) {
                            val transform = ScanPreviewTransform(request.width, request.height, size.width, size.height)
                            val points = quad.points.map(transform::toScreen)
                            val boundary = Path().apply {
                                moveTo(points[0].x, points[0].y)
                                points.drop(1).forEach { lineTo(it.x, it.y) }
                                close()
                            }
                            val ink = if (valid) Color(0xFF69C9FF) else Color(0xFFFFB4A8)
                            drawPath(boundary, Color.Black, style = Stroke(4.dp.toPx()))
                            drawPath(boundary, ink, style = Stroke(2.dp.toPx()))
                            points.forEach {
                                val center = Offset(it.x, it.y)
                                drawCircle(Color.Black, 9.dp.toPx(), center)
                                drawCircle(Color.White, 7.dp.toPx(), center)
                                drawCircle(ink, 4.dp.toPx(), center)
                            }
                        }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((mode, label) in listOf(ScanEnhance.ORIGINAL to R.string.s7_scan_original, ScanEnhance.COLOR to R.string.s7_scan_color,
                        ScanEnhance.GRAY to R.string.doc_scan_gray, ScanEnhance.BW to R.string.doc_scan_bw)) {
                        FilterChip(selected = enhance == mode, onClick = { enhance = mode }, label = { Text(stringResource(label)) })
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (request.canNext) Button(onClick = { choose(DocScanBroker.Action.NEXT) }, enabled = valid && image != null) {
                        Text(stringResource(if (request.camera) R.string.doc_scan_take_next else R.string.doc_scan_next_image))
                    }
                    if (request.canFinish) Button(onClick = { choose(DocScanBroker.Action.FINISH) }, enabled = valid && image != null) {
                        Text(stringResource(finishLabel))
                    }
                    if (request.camera) TextButton(onClick = { choose(DocScanBroker.Action.RETAKE) }) {
                        Text(stringResource(R.string.doc_scan_retake))
                    }
                    TextButton(onClick = cancel) { Text(stringResource(R.string.doc_scan_cancel)) }
                }
            }
        }
    }
}
