package dev.aiharness.core.data.settings

import dev.aiharness.core.engine.SpeechInputRoute

/** A preference is not capture or upload consent. */
enum class DictationRoutePreference(val wireKey: String, val route: SpeechInputRoute?) {
    SYSTEM("system", SpeechInputRoute.SYSTEM_ON_DEVICE),
    QWEN("qwen", SpeechInputRoute.LOCAL_QWEN),
    SENSEVOICE("sensevoice", SpeechInputRoute.LOCAL_SENSEVOICE),
    STREAMING("streaming", SpeechInputRoute.LOCAL_STREAMING),
    CLOUD_SENTENCES("cloud_sentences", SpeechInputRoute.CLOUD),
    CLOUD_REALTIME("cloud_realtime", SpeechInputRoute.CLOUD_REALTIME);

    companion object {
        fun fromWireKey(key: String?) = entries.firstOrNull { it.wireKey == key && it.route != null } ?: SYSTEM
    }
}
