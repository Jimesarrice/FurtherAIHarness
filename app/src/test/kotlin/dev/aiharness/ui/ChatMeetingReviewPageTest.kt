package dev.aiharness.ui

import android.app.Application
import androidx.lifecycle.Lifecycle
import dev.aiharness.feature.workspace.ManualMeetingActionReview.State
import dev.aiharness.feature.workspace.MeetingActionError
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatMeetingReviewPageTest {
    @Test fun `open only lists metadata then exact selection needs distinct consent and uses only the approved request`() = runTest {
        withPage { _, page, reader, fake ->
            assertNull(page.panel)
            val picker = picker(page)
            assertEquals(1, reader.listCalls)
            assertTrue(reader.reads.isEmpty())
            page.select(picker, "Selected synthetic meeting") // Title, even unique, is not an identity.
            page.select(picker, "missing-id")
            assertTrue(page.panel === picker)
            val attempt = choose(page, picker)
            assertEquals(REVIEW_FIXTURE_ID, attempt.meeting.id)
            val consent = assertIs<State.Consent>(attempt.review.state.value)
            assertEquals(reviewSnapshot(REVIEW_TRANSCRIPT).source, consent.source)
            assertEquals("Synthetic review provider", consent.target.providerName)
            assertEquals("fake-extraction-model", consent.target.modelId)
            assertEquals("https://synthetic.invalid:8111", consent.target.endpointHost)
            assertEquals(0, fake.created)
            assertTrue(fake.requests.isEmpty())
            attempt.review.confirm(consent)
            attempt.review.confirm(consent)
            runCurrent()
            val ready = assertIs<State.Ready>(attempt.review.state.value)
            assertEquals(consent.source, ready.proposals.source)
            assertEquals("Plan", ready.proposals.candidates.single().evidence.single().quote)
            assertEquals(1, fake.created)
            val request = fake.requests.single()
            assertEquals(consent.target.modelId, request.model)
            assertEquals(2, request.messages.size)
            assertContains(request.messages.last().content, "Plan on Friday.\\r\\nSecond line 😀")
            assertTrue(request.messages.none { "current-chat" in it.content || "Not input" in it.content || attempt.meeting.title in it.content })
            assertTrue(request.tools.isEmpty())
            assertTrue(reader.reads.size >= 4)
            assertEquals(setOf(REVIEW_FIXTURE_ID), reader.reads.toSet())
            assertEquals(listOf(REVIEW_FIXTURE_ID), reader.watches)
            page.dismiss(attempt)
            assertNull(page.panel)
            assertEquals(State.Idle, attempt.review.state.value)
            attempt.review.confirm(consent)
            runCurrent()
            assertEquals(1, fake.requests.size)
        }
    }

    @Test fun `denial and obsolete picker and consent callbacks never authorize a newer identical selection`() = runTest {
        withPage { _, page, reader, fake ->
            val firstPicker = picker(page)
            page.dismiss(firstPicker)
            page.dismiss(firstPicker)
            assertTrue(reader.watches.isEmpty())
            val secondPicker = picker(page)
            page.select(firstPicker, REVIEW_FIXTURE_ID)
            assertTrue(page.panel === secondPicker)
            val first = choose(page, secondPicker)
            val old = assertIs<State.Consent>(first.review.state.value)
            page.dismiss(first)
            val second = choose(page)
            val next = assertIs<State.Consent>(second.review.state.value)
            assertEquals(old.source, next.source)
            first.review.confirm(old)
            second.review.confirm(old)
            page.dismiss(first)
            runCurrent()
            assertTrue(page.panel === second)
            assertTrue(second.review.state.value === next)
            assertEquals(0, fake.created)
            page.dismiss(second)
            assertNull(page.panel)
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test fun `source identity is exact raw text and latest config or endpoint change refuses before engine`() = runTest {
        withPage { _, page, reader, fake ->
            val first = choose(page)
            val consent = assertIs<State.Consent>(first.review.state.value)
            // Change the one-shot read only; do not depend on the observer catching it first.
            reader.readResult = { reviewSnapshot(REVIEW_TRANSCRIPT.replace("\r\n", "\n")) }
            first.review.confirm(consent)
            runCurrent()
            assertEquals(State.Failed(MeetingActionError.SOURCE_CHANGED), first.review.state.value)
            page.dismiss(first)
            reader.readResult = { reader.exact.value }
            for (config in listOf(fake.config(model = "new"), fake.config(endpoint = "https://new.invalid/v1"), fake.config(key = "rotated"))) {
                fake.config = fake.config()
                val attempt = choose(page)
                val pending = assertIs<State.Consent>(attempt.review.state.value)
                fake.config = config
                attempt.review.confirm(pending)
                runCurrent()
                assertEquals(State.Failed(MeetingActionError.CONFIGURATION_CHANGED), attempt.review.state.value)
                page.dismiss(attempt)
            }
            reader.readResult = { reviewSnapshot(REVIEW_TRANSCRIPT, REVIEW_DECOY_ID) }
            val wrong = choose(page)
            assertEquals(State.Failed(MeetingActionError.SOURCE_CHANGED), wrong.review.state.value)
            assertEquals(0, fake.created)
        }
    }

    @Test fun `source changing while configuration revalidates cannot send and a final exact check rejects source drift`() = runTest {
        withPage { _, page, reader, fake ->
            val first = choose(page)
            val pending = assertIs<State.Consent>(first.review.state.value)
            val configCanReturn = CompletableDeferred<Unit>()
            fake.beforeReadConfig = { configCanReturn.await() }
            first.review.confirm(pending)
            runCurrent()
            assertEquals(State.Running, first.review.state.value)
            reader.readResult = { reviewSnapshot("replacement") }
            configCanReturn.complete(Unit)
            runCurrent()
            assertEquals(State.Failed(MeetingActionError.SOURCE_CHANGED), first.review.state.value)
            assertTrue(fake.requests.isEmpty())
            page.dismiss(first)

            reader.readResult = { reader.exact.value }
            val second = choose(page)
            val secondConsent = assertIs<State.Consent>(second.review.state.value)
            fake.beforeRespond = { reader.readResult = { null } }
            second.review.confirm(secondConsent)
            runCurrent()
            assertEquals(1, fake.requests.size)
            assertEquals(State.Failed(MeetingActionError.SOURCE_CHANGED), second.review.state.value)
        }
    }

    @Test fun `configuration change in flight strict evidence rejection and projected changes never leave stale results visible`() = runTest {
        withPage { _, page, reader, fake ->
            val first = choose(page)
            fake.beforeRespond = { fake.config = fake.config(model = "changed-in-flight") }
            first.review.confirm(assertIs<State.Consent>(first.review.state.value))
            runCurrent()
            assertEquals(State.Failed(MeetingActionError.CONFIGURATION_CHANGED), first.review.state.value)
            page.dismiss(first)

            fake.beforeRespond = {}
            val validResponse = fake.response
            fake.response = validResponse.replace("\"quote\":\"Plan\"", "\"quote\":\"Fake\"")
            val malformed = choose(page)
            malformed.review.confirm(assertIs<State.Consent>(malformed.review.state.value))
            runCurrent()
            assertEquals(State.Failed(MeetingActionError.EXTRACTION_FAILED), malformed.review.state.value)
            page.dismiss(malformed)

            fake.response = validResponse
            val last = choose(page)
            last.review.confirm(assertIs<State.Consent>(last.review.state.value))
            runCurrent()
            assertIs<State.Ready>(last.review.state.value)
            reader.exact.value = null
            runCurrent()
            assertEquals(State.Failed(MeetingActionError.SOURCE_CHANGED), last.review.state.value)
            assertEquals(3, fake.requests.size) // No retry, replacement request or fallback.
        }
    }

    @Test fun `background same chat reentry and different chat retire callbacks and noncancellable replies`() = runTest {
        withPage { nav, page, reader, fake ->
            val active = assertNotNull(page.activation)
            val first = choose(page)
            val consent = assertIs<State.Consent>(first.review.state.value)
            val configBlocked = CompletableDeferred<Unit>()
            fake.beforeReadConfig = { withContext(NonCancellable) { configBlocked.await() } }
            first.review.confirm(consent)
            runCurrent()
            assertEquals(State.Running, first.review.state.value)
            nav.host.lifecycle.currentState = Lifecycle.State.STARTED
            assertNull(page.activation)
            assertNull(page.panel)
            nav.host.lifecycle.currentState = Lifecycle.State.CREATED
            nav.host.lifecycle.currentState = Lifecycle.State.RESUMED
            assertNotSame(active, page.activation)
            page.open(active)
            assertNull(page.panel)
            configBlocked.complete(Unit)
            runCurrent()
            assertEquals(0, fake.created)
            assertEquals(State.Idle, first.review.state.value)
            fake.beforeReadConfig = {}

            val oldAttempt = choose(page)
            val oldConsent = assertIs<State.Consent>(oldAttempt.review.state.value)
            val late = CompletableDeferred<Unit>()
            fake.beforeRespond = { withContext(NonCancellable) { late.await() } }
            oldAttempt.review.confirm(oldConsent)
            runCurrent()
            assertEquals(1, fake.requests.size)
            nav.navigate("current-chat")
            assertNull(page.panel)
            assertNull(page.activation)
            val duplicate = nav.bind(backgroundScope, reader, fake)
            val duplicateAttempt = choose(duplicate)
            nav.navigate("another-chat")
            assertNull(duplicate.panel)
            val other = nav.bind(backgroundScope, reader, fake)
            val otherAttempt = choose(other)
            late.complete(Unit)
            runCurrent()
            assertIs<State.Consent>(otherAttempt.review.state.value)
            assertEquals(State.Idle, duplicateAttempt.review.state.value)
            assertEquals(State.Idle, oldAttempt.review.state.value)
            nav.pop()
            nav.pop()
            assertNotNull(page.activation)
            assertNull(page.panel)
            oldAttempt.review.confirm(oldConsent)
            runCurrent()
            assertEquals(1, fake.requests.size)
        }
    }

    private inline fun TestScope.withPage(block: (ChatReviewNavFixture, ChatMeetingReviewPage, FakeReviewReader, FakeReviewExtraction) -> Unit) {
        val nav = ChatReviewNavFixture()
        val reader = FakeReviewReader()
        val extraction = FakeReviewExtraction()
        try { block(nav, nav.bind(backgroundScope, reader, extraction), reader, extraction) } finally { nav.close() }
    }

    private fun TestScope.picker(page: ChatMeetingReviewPage): ChatMeetingReviewPage.Picker {
        page.open(assertNotNull(page.activation))
        runCurrent()
        return assertIs<ChatMeetingReviewPage.Picker>(page.panel)
    }

    private fun TestScope.choose(page: ChatMeetingReviewPage, picker: ChatMeetingReviewPage.Picker = picker(page)): ChatMeetingReviewPage.Attempt {
        page.select(picker, REVIEW_FIXTURE_ID)
        runCurrent()
        return assertIs<ChatMeetingReviewPage.Attempt>(page.panel)
    }
}
