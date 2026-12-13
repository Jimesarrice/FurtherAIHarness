package dev.aiharness.feature.chat

import dev.aiharness.core.data.settings.LocalContentPrivacy
import dev.aiharness.core.engine.LocalContentSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LocalContentGateTest {
    private val sources = setOf(LocalContentSource.SMS)

    @Test fun missingAuditFailsClosedAndNeverAsks() = runTest {
        val gate = LocalContentGate("fixture", "target", null) { error("must not ask without audit") }
        assertFalse(gate.authorize(sources))
        assertTrue(gate.authorize(emptySet()))
    }

    @Test fun askNeverReusesApprovalsOrDenials() = runTest {
        val decisions = mutableListOf<String>()
        val audit = LocalContentAudit { _, _, _, decision -> decisions += decision }
        for (onward in listOf(false, true)) {
            var prompts = 0
            val gate = LocalContentGate("chat", "target", audit, LocalContentPrivacy.ASK, onward = onward) {
                assertEquals(sources, it)
                ++prompts % 2 == 1
            }
            assertTrue(gate.authorize(sources))
            assertFalse(gate.authorize(sources))
            assertTrue(gate.authorize(sources))
            assertEquals(3, prompts)
        }
        assertEquals(listOf("approved", "denied", "approved", "approved", "denied", "approved"), decisions)
    }

    @Test fun implicitAllowPreservesModelDefaultAndExplicitAllowIgnoresPriorToolDenial() = runTest {
        var snapshot = PrivacySnapshot(LocalContentPrivacy.ALLOW)
        val decisions = mutableListOf<String>()
        val audit = LocalContentAudit { _, target, _, decision -> decisions += "$target:$decision" }
        val model = LocalContentGate("chat", "model", audit, readMode = { snapshot }) { error("unexpected model prompt") }
        var prompts = 0
        val tool = LocalContentGate("chat", "tool", audit, onward = true, readMode = { snapshot }) {
            prompts++
            false
        }
        assertTrue(model.authorize(sources))
        assertFalse(tool.authorize(sources))
        snapshot = snapshot.copy(revision = 1, explicitlySelected = true)
        assertTrue(tool.authorize(sources))
        assertTrue(tool.authorize(sources))
        assertEquals(1, prompts)
        assertEquals(listOf("model:approved", "tool:denied", "tool:approved", "tool:approved"), decisions)
    }

    @Test fun perRequestToolConsentDoesNotReuseAllowModeGrantsAndExpiresOnRevisionChange() = runTest {
        var snapshot = PrivacySnapshot(LocalContentPrivacy.ALLOW, explicitlySelected = true)
        var prompts = 0
        val decisions = mutableListOf<String>()
        val audit = LocalContentAudit { _, _, _, decision -> decisions += decision }
        val gate = LocalContentGate("chat", "media_task", audit, onward = true,
            requiresFreshConsent = true, readMode = { snapshot },
        ) {
            if (++prompts == 2) snapshot = snapshot.copy(revision = 2)
            true
        }
        assertTrue(gate.authorize(sources))
        assertFalse(gate.authorize(sources))
        assertTrue(gate.authorize(sources))
        snapshot = PrivacySnapshot(LocalContentPrivacy.LOCAL_ONLY, 3)
        assertFalse(gate.authorize(sources))
        assertEquals(3, prompts)
        assertEquals(listOf("approved", "approved", "approved", "denied"), decisions)
    }

    @Test fun allowAndLocalOnlyDoNotPromptAndStillAudit() = runTest {
        val decisions = mutableListOf<String>()
        val audit = LocalContentAudit { _, _, _, decision -> decisions += decision }
        val allow = LocalContentGate("chat", "model", audit, LocalContentPrivacy.ALLOW) { error("unexpected prompt") }
        val local = LocalContentGate("chat", "model", audit, LocalContentPrivacy.LOCAL_ONLY) { error("unexpected prompt") }
        assertTrue(allow.authorize(sources))
        assertFalse(local.authorize(sources))
        assertTrue(local.authorize(emptySet()))
        assertEquals(listOf("approved", "denied"), decisions)
        val auditFailure = LocalContentGate("chat", "model", LocalContentAudit { _, _, _, _ -> error("not saved") },
            LocalContentPrivacy.ALLOW) { error("unexpected prompt") }
        assertFalse(auditFailure.authorize(sources))
    }

    @Test fun timeoutAndCancellationAreDifferentAuditDecisions() = runTest {
        val decisions = mutableListOf<String>()
        val gate = LocalContentGate("fixture", "target", LocalContentAudit { _, _, _, decision -> decisions += decision }) {
            awaitCancellation()
        }
        assertFalse(gate.authorize(sources))
        val launched = launch {
            try {
                gate.authorize(sources)
                error("cancellation must propagate")
            } catch (e: CancellationException) {
                throw e
            }
        }
        runCurrent()
        launched.cancel()
        launched.join()
        assertEquals(listOf("timeout", "cancelled"), decisions)
    }
}
