package dev.aiharness.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.aiharness.R
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppProgressBar
import dev.aiharness.core.ui.components.ConfirmationHapticEffect
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.launch
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.device.PdfSignBroker
import java.io.File
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

@HiltViewModel
class PdfSignViewModel @Inject constructor(val broker: PdfSignBroker) : ViewModel()

/** Shows the signature pad when pdf_sign asks for one. Leaving the screen cancels the request, so nothing is signed implicitly. */
@Composable
internal fun PdfSignDialog(sessionId: String, viewModel: PdfSignViewModel = hiltViewModel()) {
    val broker = viewModel.broker
    val request by broker.request.collectAsStateWithLifecycle()
    var started by remember(broker, sessionId) { mutableStateOf(false) }
    LifecycleStartEffect(broker, sessionId) {
        broker.attachUi(sessionId)
        started = true
        onStopOrDispose {
            started = false
            broker.detachUi(sessionId)
        }
    }
    if (!started) return
    val pending = request?.takeIf { it.sessionId == sessionId } ?: return
    ConfirmationHapticEffect(pending.id)
    key(pending.id) { SignFlow(pending, broker) }
}

@Composable
private fun SignFlow(request: PdfSignBroker.Request, broker: PdfSignBroker) {
    val strokes = remember { mutableStateListOf<List<Offset>>() }
    var png by remember { mutableStateOf<ByteArray?>(null) }
    var fromSaved by remember { mutableStateOf(false) }
    var padSize by remember { mutableStateOf(IntSize.Zero) }
    val scope = rememberCoroutineScope()
    val inkPx = with(LocalDensity.current) { 5.dp.toPx() }
    val colors = AppTheme.extendedColors
    val cancel = { broker.respond(request.id, null) }
    Dialog(onDismissRequest = cancel, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(
            modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
            color = MaterialTheme.colorScheme.surface,
            contentColor = colors.label,
        ) {
            Column(Modifier.fillMaxSize().padding(Tokens.spaceLg), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                Text(stringResource(R.string.pdf_sign_title), Modifier.semantics { heading() }, style = AppType.Title2)
                val current = png
                if (current == null) {
                    PadStage(
                        strokes = strokes,
                        inkPx = inkPx,
                        hasSaved = request.hasSaved,
                        onSize = { padSize = it },
                        onClear = { strokes.clear() },
                        onUseSaved = {
                            scope.launch {
                                val saved = broker.savedSignature()
                                if (saved != null && png == null) {
                                    fromSaved = true
                                    png = saved
                                }
                            }
                        },
                        onNext = { png = exportSignature(strokes, padSize, inkPx); fromSaved = false },
                        onCancel = cancel,
                    )
                } else {
                    PlaceStage(request, broker, current, fromSaved, onBack = { png = null }, onCancel = cancel)
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.PadStage(
    strokes: MutableList<List<Offset>>,
    inkPx: Float,
    hasSaved: Boolean,
    onSize: (IntSize) -> Unit,
    onClear: () -> Unit,
    onUseSaved: () -> Unit,
    onNext: () -> Unit,
    onCancel: () -> Unit,
) {
    Text(stringResource(R.string.pdf_sign_pad_hint), style = AppType.Subhead, color = AppTheme.extendedColors.secondaryLabel)
    Canvas(
        Modifier.fillMaxWidth().weight(1f).background(Color.White).onSizeChanged(onSize).pointerInput(Unit) {
            detectDragGestures(
                onDragStart = { strokes.add(listOf(it)) },
                onDrag = { change, _ ->
                    change.consume()
                    if (strokes.isNotEmpty()) strokes[strokes.lastIndex] = strokes.last() + change.position
                },
            )
        },
    ) {
        strokes.forEach { points ->
            if (points.size > 1) {
                val path = Path().apply { moveTo(points[0].x, points[0].y); points.drop(1).forEach { lineTo(it.x, it.y) } }
                drawPath(path, Color.Black, style = Stroke(width = inkPx, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
    ) {
        AppButton(stringResource(CoreR.string.ds_cancel), onCancel, AppButtonStyle.Plain, tag = "pdf-sign-cancel")
        AppButton(stringResource(R.string.pdf_sign_clear), onClear, AppButtonStyle.Plain, enabled = strokes.isNotEmpty(), tag = "pdf-sign-clear")
        if (hasSaved) AppButton(stringResource(R.string.pdf_sign_use_saved), onUseSaved, AppButtonStyle.Plain, tag = "pdf-sign-saved")
        AppButton(
            stringResource(R.string.pdf_sign_next), onNext, AppButtonStyle.Filled,
            enabled = strokes.any { it.size > 1 }, tag = "pdf-sign-next",
        )
    }
}

/** Draws the strokes tightly cropped on a transparent background so the stamp has no white box. */
private fun exportSignature(strokes: List<List<Offset>>, size: IntSize, inkPx: Float): ByteArray {
    val points = strokes.flatten()
    require(points.size > 1 && size.width > 0 && size.height > 0) { "signature is empty" }
    val pad = inkPx
    val left = (points.minOf { it.x } - pad).toInt().coerceAtLeast(0)
    val top = (points.minOf { it.y } - pad).toInt().coerceAtLeast(0)
    val right = (points.maxOf { it.x } + pad).toInt().coerceAtMost(size.width)
    val bottom = (points.maxOf { it.y } + pad).toInt().coerceAtMost(size.height)
    val width = (right - left).coerceAtLeast(1)
    val height = (bottom - top).coerceAtLeast(1)
    val scale = minOf(1f, 768f / maxOf(width, height))
    val bitmap = Bitmap.createBitmap(
        (width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1),
        Bitmap.Config.ARGB_8888,
    )
    try {
        val canvas = android.graphics.Canvas(bitmap).apply { scale(scale, scale) }
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = inkPx
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
        strokes.filter { it.size > 1 }.forEach { pts ->
            val path = android.graphics.Path().apply { moveTo(pts[0].x - left, pts[0].y - top); pts.drop(1).forEach { lineTo(it.x - left, it.y - top) } }
            canvas.drawPath(path, paint)
        }
        val out = java.io.ByteArrayOutputStream()
        check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)) { "encode failed" }
        return out.toByteArray()
    } finally {
        bitmap.recycle()
    }
}

// SECTION place: page preview, drag, size, confirm
@Composable
private fun ColumnScope.PlaceStage(
    request: PdfSignBroker.Request,
    broker: PdfSignBroker,
    png: ByteArray,
    fromSaved: Boolean,
    onBack: () -> Unit,
    onCancel: () -> Unit,
) {
    val bounds = request.bounds
    var preview by remember { mutableStateOf<SigningPreview?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(request.id, png) {
        // Assign on IO so cancellation during the dispatch back still leaves both bitmaps owned here.
        var loaded: SigningPreview? = null
        try {
            withContext(Dispatchers.IO) { loaded = loadSigningPreview(request, png) }
            preview = loaded
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            loaded?.let { it.page.recycle(); it.signature.recycle() }
        }
    }

    val current = preview
    var save by remember { mutableStateOf(false) }
    var width by remember(current) { mutableStateOf(minOf(140f, current?.maxWidth ?: 140f)) }
    var left by remember { mutableStateOf(bounds.width * 0.15f) }
    var top by remember { mutableStateOf(bounds.height * 0.65f) }
    var pageVisible by remember { mutableStateOf(false) }
    val height = width * (current?.aspect ?: 1f)
    val x = left.coerceIn(0f, (bounds.width - width).coerceAtLeast(0f))
    val y = top.coerceIn(0f, (bounds.height - height).coerceAtLeast(0f))
    if (current != null) {
        Text(stringResource(R.string.pdf_sign_place_hint, request.page), style = AppType.Subhead)
        SigningPage(
            current, bounds.width, bounds.height, x, y, width, height,
            Modifier.fillMaxWidth().weight(1f),
            onVisible = { pageVisible = it },
            onDrag = { delta ->
                val maxLeft = (bounds.width - width).coerceAtLeast(0f)
                val maxTop = (bounds.height - height).coerceAtLeast(0f)
                left = (left.coerceIn(0f, maxLeft) + delta.x).coerceIn(0f, maxLeft)
                top = (top.coerceIn(0f, maxTop) + delta.y).coerceIn(0f, maxTop)
            },
        )
        val sizeLabel = stringResource(R.string.pdf_sign_size)
        Text(sizeLabel, style = AppType.Subhead)
        Slider(
            value = width,
            onValueChange = { next -> width = next; left = x; top = y },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = sizeLabel },
            valueRange = PdfSignBroker.MIN_WIDTH..current.maxWidth,
            enabled = current.maxWidth > PdfSignBroker.MIN_WIDTH,
        )
        if (!fromSaved) {
            Row(
                Modifier.fillMaxWidth().toggleable(save, role = Role.Checkbox) { save = it },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
            ) {
                Checkbox(save, onCheckedChange = null)
                Text(stringResource(R.string.pdf_sign_save), style = AppType.Subhead)
            }
        }
    } else {
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            if (failed) Text(stringResource(R.string.pdf_sign_render_error), color = MaterialTheme.colorScheme.error)
            else AppProgressBar(progress = null, modifier = Modifier.fillMaxWidth())
        }
    }
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
    ) {
        AppButton(stringResource(CoreR.string.ds_cancel), onCancel, AppButtonStyle.Plain, tag = "pdf-sign-place-cancel")
        AppButton(stringResource(R.string.pdf_sign_back), onBack, AppButtonStyle.Plain, tag = "pdf-sign-back")
        AppButton(
            stringResource(R.string.pdf_sign_confirm),
            onClick = {
                if (current != null && pageVisible) {
                    val pdfX = (bounds.left + x).coerceIn(bounds.left, bounds.right - width)
                    val pdfY = (bounds.top - y - height).coerceIn(bounds.bottom, bounds.top - height)
                    broker.respond(request.id, PdfSignBroker.Placement(png, pdfX, pdfY, width, save && !fromSaved))
                }
            },
            style = AppButtonStyle.Filled,
            enabled = current != null && pageVisible,
            tag = "pdf-sign-confirm",
        )
    }
}

@Composable
private fun SigningPage(
    preview: SigningPreview,
    pageWidth: Float,
    pageHeight: Float,
    left: Float,
    top: Float,
    signatureWidth: Float,
    signatureHeight: Float,
    modifier: Modifier,
    onVisible: (Boolean) -> Unit,
    onDrag: (Offset) -> Unit,
) {
    val drag by androidx.compose.runtime.rememberUpdatedState(onDrag)
    var displaySize by remember { mutableStateOf(IntSize.Zero) }
    val pageImage = remember(preview) { preview.page.asImageBitmap() }
    val signatureImage = remember(preview) { preview.signature.asImageBitmap() }
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val scale = minOf(maxWidth.value / pageWidth, maxHeight.value / pageHeight)
        Box(
            Modifier.size((pageWidth * scale).dp, (pageHeight * scale).dp).onSizeChanged {
                displaySize = it
                onVisible(it.width > 0 && it.height > 0)
            },
        ) {
            Image(pageImage, contentDescription = null, Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
            if (displaySize.width > 0 && displaySize.height > 0) {
                val pxX = displaySize.width / pageWidth
                val pxY = displaySize.height / pageHeight
                Image(
                    signatureImage,
                    contentDescription = stringResource(R.string.pdf_sign_title),
                    modifier = Modifier.align(AbsoluteAlignment.TopLeft)
                        .absoluteOffset { IntOffset((left * pxX).roundToInt(), (top * pxY).roundToInt()) }
                        .size(
                            with(LocalDensity.current) { (signatureWidth * pxX).toDp() },
                            with(LocalDensity.current) { (signatureHeight * pxY).toDp() },
                        )
                        .pointerInput(pxX, pxY) {
                            detectDragGestures { change, delta ->
                                change.consume()
                                drag(Offset(delta.x / pxX, delta.y / pxY))
                            }
                        },
                    contentScale = ContentScale.FillBounds,
                )
            }
        }
    }
}

private class SigningPreview(val page: Bitmap, val signature: Bitmap, val aspect: Float, val maxWidth: Float)

private fun loadSigningPreview(request: PdfSignBroker.Request, png: ByteArray): SigningPreview {
    val bounds = request.bounds
    // PdfRenderer may render a crop box, which cannot be mapped to the media box by scaling alone.
    require(bounds.cropMatchesMedia && bounds.width.isFinite() && bounds.height.isFinite() &&
        bounds.width > 0f && bounds.height > 0f)
    require(png.size in 1..PdfSignBroker.MAX_PNG)
    val signature = requireNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
    try {
        val aspect = signature.height.toFloat() / signature.width
        var maxWidth = minOf(PdfSignBroker.MAX_WIDTH, bounds.width, bounds.height / aspect)
        // Use the same float bounds as drawImage's validation, including at the far edges.
        if (bounds.right - maxWidth < bounds.left || bounds.top - maxWidth * aspect < bounds.bottom) {
            maxWidth = Math.nextDown(maxWidth)
        }
        require(maxWidth >= PdfSignBroker.MIN_WIDTH)
        val page = renderSigningPage(request)
        return SigningPreview(page, signature, aspect, maxWidth)
    } catch (failure: Throwable) {
        signature.recycle()
        throw failure
    }
}

private fun renderSigningPage(request: PdfSignBroker.Request): Bitmap {
    var bitmap: Bitmap? = null
    try {
        val fd = ParcelFileDescriptor.open(File(request.path), ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(fd) // Owns and closes fd on success.
        } catch (failure: Throwable) {
            fd.close()
            throw failure
        }
        renderer.use { pdf ->
            pdf.openPage(request.page - 1).use { page ->
                // The renderer reports integer points. Reject real geometry mismatches, not rounding.
                require(page.width > 0 && page.height > 0 &&
                    abs(page.width - request.bounds.width) < 1f && abs(page.height - request.bounds.height) < 1f)
                val scale = minOf(2f, 1600f / maxOf(page.width, page.height))
                val width = (page.width * scale).roundToInt().coerceIn(1, 1600)
                val height = (page.height * scale).roundToInt().coerceIn(1, 1600)
                val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap = target
                target.eraseColor(android.graphics.Color.WHITE)
                page.render(target, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
        return checkNotNull(bitmap)
    } catch (failure: Throwable) {
        bitmap?.recycle()
        throw failure
    }
}