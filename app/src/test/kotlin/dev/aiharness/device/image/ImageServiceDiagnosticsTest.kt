package dev.aiharness.device.image

import android.app.ForegroundServiceStartNotAllowedException
import dev.aiharness.engine.image.ImageError
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImageServiceDiagnosticsTest {
    @Test fun realBackgroundStartDenialHasDistinctCodeAtEitherStage() {
        val denial = ForegroundServiceStartNotAllowedException("background start denied")
        ImageServiceStage.entries.forEach { stage ->
            assertEquals(ImageError.SERVICE_BACKGROUND_START_DENIED, stage.classify(denial))
        }
    }

    @Test fun invalidTypeOrPermissionIsAForegroundPromotionFailure() {
        for (exception in listOf(SecurityException("permission"), IllegalArgumentException("type"))) {
            assertEquals(ImageError.SERVICE_FOREGROUND_PROMOTION_FAILED, ImageServiceStage.PROMOTE.classify(exception))
        }
    }

    @Test fun genericStartExceptionDoesNotClaimTheAppWasInBackground() {
        for (exception in listOf(IllegalStateException("not resolved"), SecurityException("permission"))) {
            assertEquals(ImageError.SERVICE_START_FAILED, ImageServiceStage.START.classify(exception))
        }
    }
}
