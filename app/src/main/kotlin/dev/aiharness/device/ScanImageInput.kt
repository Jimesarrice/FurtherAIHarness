package dev.aiharness.device

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun interface ScanCamera { suspend fun capture(file: File) }
internal fun interface ScanImageDecoder { fun decode(file: File): Bitmap }

internal class SystemScanCamera(private val context: Context, private val capabilities: CapabilityBroker) : ScanCamera {
    override suspend fun capture(file: File) {
        capabilities.ensureForeground()
        withContext(Dispatchers.Main) {
            val activity = capabilities.requireForegroundActivity() as? ComponentActivity
                ?: error("CHAT_UI_REQUIRED：当前界面无法接收相机结果")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            val flags = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                clipData = ClipData.newRawUri("scan photo", uri)
                addFlags(flags)
            }
            val result = CompletableDeferred<Int>()
            val launcher = activity.activityResultRegistry.register(
                "doc-scan-${UUID.randomUUID()}", ActivityResultContracts.StartActivityForResult(),
            ) { result.complete(it.resultCode) }
            try {
                try { launcher.launch(intent) }
                catch (_: ActivityNotFoundException) { error("INTENT_HANDLER_NOT_FOUND：没有可用的系统相机") }
                val code = withTimeoutOrNull(5 * 60_000L) { result.await() } ?: throw ScanAborted()
                if (code != Activity.RESULT_OK) throw ScanAborted()
                require(file.length() > 0) { "SCAN_CAMERA_EMPTY：相机未返回照片" }
            } finally {
                try { launcher.unregister() } finally { context.revokeUriPermission(uri, flags) }
            }
        }
    }
}

internal object AndroidScanImageDecoder : ScanImageDecoder {
    private const val maxEdge = 3000

    override fun decode(file: File): Bitmap {
        if (Build.VERSION.SDK_INT >= 28) {
            // ImageDecoder applies all EXIF orientations (including mirrored orientations).
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (w, h) = fit(info.size.width, info.size.height)
                decoder.setTargetSize(w, h)
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "SCAN_IMAGE_INVALID：无法读取图片" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample >= maxEdge * 2) sample *= 2
        var bitmap = checkNotNull(BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        })) { "SCAN_IMAGE_INVALID：无法解码图片" }
        try {
            val (w, h) = fit(bitmap.width, bitmap.height)
            if (bitmap.width != w || bitmap.height != h) {
                val scaled = Bitmap.createScaledBitmap(bitmap, w, h, true)
                if (scaled !== bitmap) { bitmap.recycle(); bitmap = scaled }
            }
            val orientation = try {
                ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } catch (_: IOException) { ExifInterface.ORIENTATION_NORMAL }
            val matrix = Matrix().apply {
                when (orientation) {
                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
                    ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
                    ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
                    ExifInterface.ORIENTATION_TRANSPOSE -> { setRotate(90f); postScale(-1f, 1f) }
                    ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
                    ExifInterface.ORIENTATION_TRANSVERSE -> { setRotate(-90f); postScale(-1f, 1f) }
                    ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
                }
            }
            if (!matrix.isIdentity) {
                val oriented = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                if (oriented !== bitmap) { bitmap.recycle(); bitmap = oriented }
            }
            return bitmap
        } catch (t: Throwable) { bitmap.recycle(); throw t }
    }

    private fun fit(w: Int, h: Int): Pair<Int, Int> {
        val scale = minOf(1.0, maxEdge.toDouble() / maxOf(w, h))
        return (w * scale).roundToInt().coerceAtLeast(1) to (h * scale).roundToInt().coerceAtLeast(1)
    }
}
