package dev.aiharness.device.image

import android.app.ForegroundServiceStartNotAllowedException
import android.os.Build
import android.util.Log
import dev.aiharness.engine.image.ImageError

internal enum class ImageServiceStage {
    START, PROMOTE;

    fun classify(error: RuntimeException): ImageError = when {
        Build.VERSION.SDK_INT >= 31 && error is ForegroundServiceStartNotAllowedException ->
            ImageError.SERVICE_BACKGROUND_START_DENIED
        this == PROMOTE -> ImageError.SERVICE_FOREGROUND_PROMOTION_FAILED
        else -> ImageError.SERVICE_START_FAILED
    }

    fun report(error: RuntimeException): ImageError = classify(error).also { code ->
        // Neither service call receives prompts, reference paths or generated content.
        Log.w("AIH-LOCAL-IMAGE", "stage=$name code=$code ${error.javaClass.name}: ${error.message.orEmpty().take(512)}")
    }
}
