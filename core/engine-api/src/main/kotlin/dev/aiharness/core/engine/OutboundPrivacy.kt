package dev.aiharness.core.engine

import java.net.URI
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext

/** Identity is opaque and process-local. Only [label] may appear in approval UI and audit. */
class OutboundRecipient private constructor(val key: String, val label: String, val requiresFreshConsent: Boolean) {
    companion object {
        fun endpoint(service: String, endpoint: String, vararg identity: String, originOnly: Boolean = false,
            requiresFreshConsent: Boolean = false,
        ): OutboundRecipient {
            val uri = URI(endpoint)
            val scheme = requireNotNull(uri.scheme).lowercase()
            val host = requireNotNull(uri.host).lowercase()
            val port = uri.port.takeIf { it >= 0 && it != (if (scheme == "https") 443 else 80) }
            val origin = "$scheme://$host" + (port?.let { ":$it" } ?: "")
            val key = fingerprint(service, if (originOnly) origin else endpoint, *identity)
            return OutboundRecipient(key, "$service · $origin", requiresFreshConsent)
        }

        fun named(label: String, vararg identity: String): OutboundRecipient =
            OutboundRecipient(fingerprint(*identity), label, false)
    }
}

fun fingerprint(vararg values: String): String = MessageDigest.getInstance("SHA-256").apply {
    for (value in values) {
        update(value.length.toString().encodeToByteArray())
        update(0.toByte())
        update(value.encodeToByteArray())
    }
}.digest().joinToString("") { "%02x".format(it) }

class OutboundPrivacyDenied(val guidance: String) : IllegalStateException(guidance)

/** Host-installed scope: carries provenance to the point where a backend has frozen the request. */
class OutboundPrivacy(
    val sources: Set<LocalContentSource>,
    private val blockedMessage: String,
    private val authorize: suspend (OutboundRecipient, String, Set<LocalContentSource>) -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OutboundPrivacy> {
        suspend fun active(): OutboundPrivacy? = currentCoroutineContext()[Key]

        suspend fun check(recipient: OutboundRecipient, request: String = "", additional: Set<LocalContentSource> = emptySet()) {
            active()?.requireConsent(recipient, request, additional)
        }
    }

    // One scope per invocation. A denied redirect must not refund a request already made.
    private val approvals = java.util.concurrent.atomic.AtomicInteger()
    val approvedRequests: Int get() = approvals.get()
    @Volatile var denied: Boolean = false
        private set

    suspend fun requireConsent(recipient: OutboundRecipient, request: String, additional: Set<LocalContentSource>) {
        val all = sources + additional
        try {
            if (all.isNotEmpty() && !authorize(recipient, request, all)) throw OutboundPrivacyDenied(blockedMessage)
            approvals.incrementAndGet()
        } catch (e: OutboundPrivacyDenied) {
            denied = true
            throw e
        }
    }
}
