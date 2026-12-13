package dev.aiharness.ui.mail

import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/** A validated OAuth redirect. [code] is null when the provider reported an error. The text form never shows either value. */
class OutlookCallback internal constructor(val code: String?, val state: String) {
    override fun toString() = "OutlookCallback(redacted)"
}

/** The redirect URI the app registers for Outlook. Only an exact match of scheme and host with no path or fragment is accepted. */
object OutlookRedirect {
    const val SCHEME = "com.jimes.aiharness.mail"
    const val HOST = "callback"
    const val URI = "$SCHEME://$HOST"
    private const val MAX_URI = 16_384
    private const val MAX_STATE = 128
    private const val MAX_CODE = 8_192
    private val KEYS = setOf("code", "state", "error")

    fun parse(raw: String?): OutlookCallback? {
        if (raw.isNullOrBlank() || raw.length > MAX_URI) return null
        val uri = try { java.net.URI(raw) } catch (_: java.net.URISyntaxException) { return null }
        if (uri.scheme != SCHEME || uri.host != HOST || uri.port != -1) return null
        if (uri.rawUserInfo != null || uri.rawFragment != null || !uri.rawPath.isNullOrEmpty()) return null
        val query = uri.rawQuery ?: return null
        val values = HashMap<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val key = decode(part.substringBefore('=')) ?: return null
            val value = decode(part.substringAfter('=', "")) ?: return null
            if (key in KEYS && values.put(key, value) != null) return null
        }
        val state = values["state"]?.takeIf { it.isNotBlank() && it.length <= MAX_STATE } ?: return null
        if (values.containsKey("error")) return OutlookCallback(null, state)
        return OutlookCallback(values["code"]?.takeIf { it.isNotBlank() && it.length <= MAX_CODE }, state)
    }

    private fun decode(text: String): String? = try {
        URLDecoder.decode(text, "UTF-8")
    } catch (_: IllegalArgumentException) {
        null
    }
}

/**
 * Hands one validated callback from the exported redirect activity to the authorization model. It keeps the callback in
 * memory only, holds at most one, and gives it out exactly once. It performs no network call and writes nothing.
 */
@Singleton
class OutlookCallbackBroker @Inject constructor() {
    private val pending = AtomicReference<OutlookCallback?>(null)

    /** Invalid input is ignored and never replaces a callback that is already waiting. */
    fun deliver(raw: String?) {
        val callback = OutlookRedirect.parse(raw) ?: return
        pending.set(callback)
    }

    fun take(): OutlookCallback? = pending.getAndSet(null)

    fun clear() { pending.set(null) }
}
