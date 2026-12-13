package dev.aiharness.core.data.settings

enum class InterpretPair {
    ZH_EN, ZH_JA, EN_JA;

    companion object {
        /** Both legacy directions describe the same bilingual pair. */
        fun fromStoredName(name: String?): InterpretPair = when (name) {
            "EN_ZH" -> ZH_EN
            else -> entries.firstOrNull { it.name == name } ?: ZH_EN
        }
    }
}
enum class InterpretRoutePreference { LOCAL, LIVE_CLOUD, ALTERNATE_CLOUD }

data class InterpretSettings(
    val pair: InterpretPair = InterpretPair.ZH_EN,
    val route: InterpretRoutePreference = InterpretRoutePreference.LOCAL,
    val maxMinutes: Int = 30,
) {
    companion object { val DURATION_RANGE = 1..30 }
}
