package dev.aiharness.navigation

import dev.aiharness.BuildConfig

internal const val DIAGNOSTICS_CATEGORY = "diagnostics"
internal const val CONTEXT_PROBE_CHOICE = "probe-model"

internal fun settingsRouteAvailable(
    destination: Destination,
    category: String? = null,
    choice: String? = null,
    debug: Boolean = BuildConfig.DEBUG,
): Boolean = debug || when (destination) {
    Destination.DEVICE, Destination.COMPONENT_GALLERY, Destination.LAB -> false
    Destination.SETTINGS_CATEGORY -> category != DIAGNOSTICS_CATEGORY
    Destination.SETTINGS_CHOICE -> category != DIAGNOSTICS_CATEGORY && choice != CONTEXT_PROBE_CHOICE
    else -> true
}
