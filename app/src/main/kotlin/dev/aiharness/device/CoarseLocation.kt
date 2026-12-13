package dev.aiharness.device

import android.location.Location
import androidx.annotation.StringRes
import dev.aiharness.core.ui.R
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface CoarseLocation {
    data class Fix(val location: Location) : CoarseLocation
    enum class Unavailable(@StringRes val message: Int) : CoarseLocation {
        DISABLED(R.string.diag_location_disabled), NO_PROVIDER(R.string.diag_location_no_provider),
        NO_FIX(R.string.diag_location_no_fix), TIMEOUT(R.string.diag_location_timeout),
    }
}

internal suspend fun coarseLocation(
    enabled: () -> Boolean,
    provider: () -> String?,
    timeoutMs: Long = 15_000,
    locate: suspend (String) -> Location?,
): CoarseLocation {
    if (!enabled()) return CoarseLocation.Unavailable.DISABLED
    val source = provider() ?: return CoarseLocation.Unavailable.NO_PROVIDER
    return withTimeoutOrNull(timeoutMs) {
        locate(source)?.let(CoarseLocation::Fix) ?: CoarseLocation.Unavailable.NO_FIX
    } ?: CoarseLocation.Unavailable.TIMEOUT
}
