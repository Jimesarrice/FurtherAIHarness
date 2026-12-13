package dev.aiharness.device.image

import dev.aiharness.core.ui.R
import dev.aiharness.engine.image.ImageError
import dev.aiharness.engine.image.ImagePhase
import dev.aiharness.engine.image.JobState

internal fun ImageError.labelRes(): Int = when (this) {
    ImageError.INVALID_ARGUMENTS -> R.string.local_image_error_invalid
    ImageError.WORKSPACE_IMAGE_REQUIRED -> R.string.local_image_error_reference
    ImageError.LICENSE_REQUIRED -> R.string.local_image_error_license
    ImageError.MODEL_MISSING -> R.string.local_image_error_model
    ImageError.BUSY -> R.string.local_image_error_busy
    ImageError.OUT_OF_MEMORY -> R.string.local_image_error_memory
    ImageError.SERVICE_UNAVAILABLE, ImageError.SERVICE_START_FAILED -> R.string.diag_image_start_failed
    ImageError.SERVICE_BACKGROUND_START_DENIED -> R.string.diag_image_background
    ImageError.SERVICE_FOREGROUND_PROMOTION_FAILED -> R.string.diag_image_foreground
    ImageError.INFERENCE_FAILED -> R.string.local_image_error_inference
    ImageError.CANCELLED -> R.string.local_image_cancelled
    ImageError.INTERRUPTED -> R.string.local_image_interrupted
}

internal fun JobState.labelRes(): Int = when (this) {
    JobState.QUEUED -> R.string.local_image_queued
    JobState.RUNNING -> R.string.local_image_running
    JobState.COMPLETED -> R.string.local_image_completed
    JobState.FAILED -> R.string.local_image_failed
    JobState.INTERRUPTED -> R.string.local_image_interrupted
    JobState.CANCELLED -> R.string.local_image_cancelled
}

internal fun ImagePhase.labelRes(): Int = when (this) {
    ImagePhase.PRECHECK -> R.string.local_image_precheck
    ImagePhase.TEXT -> R.string.local_image_text
    ImagePhase.ENCODE -> R.string.local_image_encode
    ImagePhase.PREFIX -> R.string.local_image_prefix
    ImagePhase.DENOISE -> R.string.local_image_denoise
    ImagePhase.DECODE -> R.string.local_image_decode
    ImagePhase.SAVE -> R.string.local_image_save
}
