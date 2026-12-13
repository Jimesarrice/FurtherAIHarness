package dev.aiharness.device

import java.net.URI

/** A fixed Beijing workspace ASR target, not a connection or evidence of authorization. */
internal class RealtimeDictationRecipient private constructor(val endpoint: URI) {
    enum class Route { REALTIME }

    val origin: String get() = "${endpoint.scheme}://${endpoint.rawAuthority}"
    val model: String get() = MODEL
    val route: Route get() = Route.REALTIME

    // All endpoints have the same canonical form; only the validated workspace label can vary.
    override fun equals(other: Any?): Boolean =
        other is RealtimeDictationRecipient && endpoint == other.endpoint

    override fun hashCode(): Int = endpoint.hashCode()

    override fun toString(): String = "RealtimeDictationRecipient(redacted)"

    companion object {
        private const val HOST_SUFFIX = "cn-beijing.maas.aliyuncs.com"
        private const val PATH = "/api-ws/v1/realtime"
        private const val MODEL = "qwen3-asr-flash-realtime"
        private val labelPattern = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

        /**
         * Accepts only this app's canonical ASCII DNS-label subset, without normalization.
         * A match establishes syntax only: not existence, ownership, permissions or consent.
         */
        fun fromWorkspaceLabel(label: String?): RealtimeDictationRecipient? {
            if (label == null || label.length !in 1..63 || !labelPattern.matches(label)) return null
            return RealtimeDictationRecipient(URI("wss://$label.$HOST_SUFFIX$PATH?model=$MODEL"))
        }
    }
}
