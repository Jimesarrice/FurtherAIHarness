package dev.aiharness.ui.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The exported callback activity only forwards a validated code and state. It never exchanges or logs anything. */
class OutlookCallbackTest {
    private val base = OutlookRedirect.URI

    @Test fun `a matching redirect yields the code and state`() {
        val callback = assertNotNull(OutlookRedirect.parse("$base?code=synthetic-code&state=synthetic-state"))
        assertEquals("synthetic-code", callback.code)
        assertEquals("synthetic-state", callback.state)
    }

    @Test fun `other schemes hosts paths fragments and missing state are rejected`() {
        assertNull(OutlookRedirect.parse(null))
        assertNull(OutlookRedirect.parse(""))
        assertNull(OutlookRedirect.parse("https://callback?code=c&state=s"))
        assertNull(OutlookRedirect.parse("${OutlookRedirect.SCHEME}://other?code=c&state=s"))
        assertNull(OutlookRedirect.parse("${OutlookRedirect.SCHEME}://callback/extra?code=c&state=s"))
        assertNull(OutlookRedirect.parse("$base?code=c"))
        assertNull(OutlookRedirect.parse("$base?code=c&state="))
        assertNull(OutlookRedirect.parse("$base?code=c&state=s#fragment"))
        assertNull(OutlookRedirect.parse("$base?code=c&state=" + "x".repeat(200)))
        assertNull(OutlookRedirect.parse("not a uri"))
    }

    @Test fun `a provider error keeps the state but carries no code`() {
        val callback = assertNotNull(OutlookRedirect.parse("$base?error=access_denied&code=ignored&state=s1"))
        assertNull(callback.code)
        assertEquals("s1", callback.state)
    }

    @Test fun `repeated query parameters are rejected`() {
        assertNull(OutlookRedirect.parse("$base?code=a&code=b&state=s"))
        assertNull(OutlookRedirect.parse("$base?code=a&state=s&state=t"))
    }

    @Test fun `text form never contains the authorization code`() {
        val callback = assertNotNull(OutlookRedirect.parse("$base?code=very-secret-code&state=very-secret-state"))
        val text = callback.toString()
        assertFalse(text.contains("very-secret-code"))
        assertFalse(text.contains("very-secret-state"))
    }

    @Test fun `the broker hands a callback over exactly once`() {
        val broker = OutlookCallbackBroker()
        assertNull(broker.take())
        broker.deliver("$base?code=c1&state=s1")
        assertEquals("s1", broker.take()?.state)
        assertNull(broker.take())
    }

    @Test fun `an invalid delivery is ignored and never replaces a pending one`() {
        val broker = OutlookCallbackBroker()
        broker.deliver("$base?code=c1&state=s1")
        broker.deliver("https://evil.example/callback?code=c2&state=s2")
        broker.deliver(null)
        assertEquals("s1", broker.take()?.state)
    }

    @Test fun `a newer valid delivery replaces an unconsumed one`() {
        val broker = OutlookCallbackBroker()
        broker.deliver("$base?code=c1&state=s1")
        broker.deliver("$base?code=c2&state=s2")
        assertEquals("s2", broker.take()?.state)
    }

    @Test fun `clear drops a pending callback`() {
        val broker = OutlookCallbackBroker()
        broker.deliver("$base?code=c1&state=s1")
        broker.clear()
        assertNull(broker.take())
    }
}
