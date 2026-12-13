package dev.aiharness.feature.interpret

import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_STREAMING
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_SENSEVOICE
import dev.aiharness.feature.interpret.InterpretLanguage.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InterpretSessionTest {
    private class Input : SpeechInputEngine {
        val events = mutableListOf<Channel<SpeechInputEvent>>()
        var cancelled = 0
        override fun start(): SpeechInputEngine.Capture {
            val feed = Channel<SpeechInputEvent>(Channel.UNLIMITED).also(events::add)
            return object : SpeechInputEngine.Capture {
                override val events = feed.receiveAsFlow()
                override suspend fun stop() = Unit
                override suspend fun cancel() { cancelled++ }
            }
        }
    }

    private class Link : LiveTranslateTransport.Connection {
        val feed = Channel<CloudEvent>(Channel.UNLIMITED)
        override val events = feed.receiveAsFlow()
        val submitted = mutableListOf<Byte>()
        var aborted = false
        override fun trySend(audio: ByteArray): Boolean { submitted += audio.first(); return true }
        override fun abort() { aborted = true }
    }

    @Test fun localPartialsReplaceFinalAndFailuresDoNotUseCloud() = runTest {
        val input = Input()
        val requests = mutableListOf<TranslationRequest>()
        val subtitles = mutableListOf<Subtitle>()
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator { request ->
            requests += request
            if (request.original == "bad") error("fixture failure") else "译"
        }, RecordSink { "id" }, wallMillis = { 123L })
        backgroundScope.launch { session.events.collect { if (it is SessionEvent.Caption) subtitles += it.subtitle } }
        assertTrue(session.startLocal())
        runCurrent()
        val feed = input.events.single()
        feed.send(SpeechInputEvent.Partial(0, "draft", LOCAL_STREAMING))
        runCurrent()
        assertEquals("draft", subtitles.single().original)
        assertNull(subtitles.single().translated)
        assertTrue(requests.isEmpty())
        for ((index, text) in listOf("one", "two", "bad", "four", "你好").withIndex()) {
            feed.send(SpeechInputEvent.Final(index, text, LOCAL_STREAMING)); runCurrent()
        }
        assertTrue(subtitles.last().final)
        assertEquals(setOf(LocalContentSource.RECORDING), subtitles.last().localSources)
        assertEquals(123L, subtitles.last().timestampMs)
        assertEquals(TranslationDirection(EN, ZH), requests.first().direction)
        assertEquals(TranslationDirection(ZH, EN), requests.last().direction)
        assertEquals(listOf("two", "bad", "four"), requests.last().context.map { it.original })
        assertTrue(requests.last().prompt().contains("four"))
        assertTrue(subtitles.any { it.original == "bad" && it.translationFailed })
        assertEquals(Phase.LISTENING, session.state.value.phase)
        session.end(); runCurrent()
    }

    @Test fun withoutMemoryForTranslationFinalsStayUntranslated() = runTest {
        val input = Input()
        var requests = 0
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator { requests++; "译" },
            RecordSink { "id" })
        assertTrue(session.startLocal(translate = false)); runCurrent()
        input.events.single().send(SpeechInputEvent.Final(0, "one", LOCAL_STREAMING)); runCurrent()
        val line = session.state.value.captions.single()
        assertTrue(line.final)
        assertNull(line.translated)
        assertFalse(line.translationFailed)
        assertEquals(0, requests)
        session.end(); runCurrent()
    }

    @Test fun editRetranslatesInOriginalDirectionAndLaterRequestsUseCorrectedContext() = runTest {
        val input = Input()
        val requests = mutableListOf<TranslationRequest>()
        val records = mutableListOf<InterpretRecord>()
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator {
            requests += it
            "translation for ${it.original}"
        }, RecordSink { records += it; "id" })
        assertTrue(session.startLocal()); runCurrent()
        val feed = input.events.single()
        listOf("one", "two", "three", "four", "童声传译").forEachIndexed { index, text ->
            feed.send(SpeechInputEvent.Final(index, text, LOCAL_STREAMING)); runCurrent()
        }
        assertTrue(session.editOriginal(3, "  corrected four  ")); runCurrent()
        val previous = session.state.value.captions.last()
        assertTrue(session.editOriginal(previous.sequence, "  manual correction  "))
        val pending = session.state.value.captions.last()
        assertEquals(previous.copy(original = "manual correction", translated = null, edited = true, awaitingRetranslation = true), pending)
        runCurrent()
        assertEquals(pending.copy(translated = "translation for manual correction", awaitingRetranslation = false), session.state.value.captions.last())
        assertEquals("manual correction", requests.last().original)
        assertEquals(TranslationDirection(ZH, EN), requests.last().direction) // The correction's script does not change direction.
        assertEquals(listOf("two", "three", "corrected four"), requests.last().context.map { it.original })
        feed.send(SpeechInputEvent.Final(5, "six", LOCAL_STREAMING)); runCurrent()
        assertEquals(listOf("three", "corrected four", "manual correction"), requests.last().context.map { it.original })
        session.end(); runCurrent()
        val markdown = records.single().markdown()
        assertTrue(markdown.contains("定稿 · 已手动校正"))
        assertTrue(markdown.contains("原文：\n    manual correction"))
        assertFalse(markdown.contains("童声传译"))
        assertFalse(records.single().captions[4].toString().contains("manual correction"))
    }

    @Test fun rejectsInvalidTextsDraftsDecodingAndEditsOutsideAllowedPhases() = runTest {
        val input = Input()
        val unblock = CompletableDeferred<Unit>()
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { unblock.await() }
            "译"
        }, RecordSink { "id" })
        assertFalse(session.editOriginal(0, "correction"))
        assertTrue(session.startLocal()); runCurrent()
        val feed = input.events.single()
        feed.send(SpeechInputEvent.Final(0, "source", LOCAL_STREAMING))
        feed.send(SpeechInputEvent.Partial(1, "draft", LOCAL_STREAMING))
        feed.send(SpeechInputEvent.Partial(2, "", LOCAL_STREAMING, decoding = true)); runCurrent()
        val before = session.state.value
        assertTrue(before.captions[2].decoding)
        assertFalse(session.editOriginal(1, "correction"))
        assertFalse(session.editOriginal(2, "correction"))
        assertFalse(session.editOriginal(99, "correction"))
        assertFalse(session.editOriginal(0, "   \n "))
        assertFalse(session.editOriginal(0, "  source  "))
        assertFalse(session.editOriginal(0, "x".repeat(Subtitle.MAX_EDIT_CHARS + 1)))
        assertEquals(before, session.state.value)
        session.pause(); runCurrent()
        assertTrue(session.startLocal()); runCurrent()
        assertEquals(Phase.PREPARING, session.state.value.phase)
        assertFalse(session.editOriginal(0, "correction"))
        unblock.complete(Unit); runCurrent()
        session.end(); runCurrent()
        assertEquals(Phase.ENDED, session.state.value.phase)
        assertFalse(session.editOriginal(0, "correction"))
        assertEquals("source", session.state.value.captions.first().original)
    }

    @Test fun listeningEditsShareTheLiveWorkerAndOnlyTheLatestRevisionWins() = runTest {
        val input = Input()
        val requests = mutableListOf<String>()
        val raw = CompletableDeferred<String>()
        val first = CompletableDeferred<String>()
        val last = CompletableDeferred<String>()
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator { request ->
            requests += request.original
            when (request.original) {
                "raw" -> raw.await()
                "first edit" -> first.await()
                "latest edit" -> last.await()
                else -> error("Superseded queued edit was translated")
            }
        }, RecordSink { "id" })
        assertTrue(session.startLocal()); runCurrent()
        input.events.single().send(SpeechInputEvent.Final(0, "raw", LOCAL_STREAMING)); runCurrent()
        assertTrue(session.editOriginal(0, "first edit")); runCurrent()
        assertEquals(listOf("raw"), requests)
        assertTrue(session.state.value.captions.single().awaitingRetranslation)
        raw.complete("stale live translation"); runCurrent()
        assertEquals(listOf("raw", "first edit"), requests)
        assertTrue(session.state.value.captions.single().retranslating)
        assertNull(session.state.value.captions.single().translated)
        assertTrue(session.editOriginal(0, "second edit")); runCurrent()
        assertTrue(session.editOriginal(0, "latest edit")); runCurrent()
        assertEquals(listOf("raw", "first edit"), requests)
        first.complete("stale edit translation"); runCurrent()
        assertEquals(listOf("raw", "first edit", "latest edit"), requests)
        assertTrue(session.state.value.captions.single().retranslating)
        assertNull(session.state.value.captions.single().translated)
        last.complete("latest translation"); runCurrent()
        val line = session.state.value.captions.single()
        assertEquals("latest edit", line.original)
        assertEquals("latest translation", line.translated)
        assertFalse(line.retranslating)
        assertFalse(line.awaitingRetranslation)
        session.end(); runCurrent()
    }

    @Test fun pausedEditsWaitThroughRecognitionOnlyResumeThenTranslateBeforeNewFinals() = runTest {
        val input = Input()
        val requests = mutableListOf<String>()
        val firstCorrection = CompletableDeferred<String>()
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator {
            requests += it.original
            if (it.original == "corrected one") firstCorrection.await() else "translation for ${it.original}"
        }, RecordSink { "id" })
        assertTrue(session.startLocal()); runCurrent()
        input.events.single().send(SpeechInputEvent.Final(0, "one", LOCAL_STREAMING))
        input.events.single().send(SpeechInputEvent.Final(1, "two", LOCAL_STREAMING)); runCurrent()
        session.pause(); runCurrent()
        assertTrue(session.editOriginal(1, "corrected two"))
        assertTrue(session.editOriginal(0, "corrected one")); runCurrent()
        assertEquals(listOf("one", "two"), requests)
        assertTrue(session.state.value.captions.all { it.edited && it.awaitingRetranslation && !it.retranslating && it.translated == null })

        assertTrue(session.startLocal(translate = false)); runCurrent()
        assertEquals(Phase.LISTENING, session.state.value.phase)
        input.events.last().send(SpeechInputEvent.Final(0, "recognition only", LOCAL_STREAMING)); runCurrent()
        assertEquals(listOf("one", "two"), requests)
        assertTrue(session.state.value.captions.take(2).all { it.awaitingRetranslation })
        assertFalse(session.state.value.captions.last().awaitingRetranslation)
        session.pause(); runCurrent()

        assertTrue(session.startLocal()); runCurrent()
        input.events.last().send(SpeechInputEvent.Final(0, "new live final", LOCAL_STREAMING)); runCurrent()
        assertEquals(listOf("one", "two", "corrected one"), requests)
        firstCorrection.complete("first resumed translation"); runCurrent()
        assertEquals(listOf("one", "two", "corrected one", "corrected two", "new live final"), requests)
        assertEquals(listOf("first resumed translation", "translation for corrected two", null, "translation for new live final"),
            session.state.value.captions.map { it.translated })
        assertTrue(session.state.value.captions.none { it.awaitingRetranslation || it.retranslating })
        session.end(); runCurrent()
    }

    @Test fun recognitionOnlyAdmissionWaitsForInterruptedRetranslationToReleaseItsLease() = runTest {
        val input = Input()
        val release = CompletableDeferred<Unit>()
        val requests = mutableListOf<String>()
        var leased = false
        val session = InterpretSession(backgroundScope, { _, translate ->
            if (!translate) check(!leased)
            input
        }, Translator {
            requests += it.original
            if (it.original == "corrected") {
                leased = true
                try { awaitCancellation() } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        release.await()
                        leased = false
                    }
                }
            } else "old translation"
        }, RecordSink { "id" })
        assertTrue(session.startLocal()); runCurrent()
        input.events.single().send(SpeechInputEvent.Final(0, "raw", LOCAL_STREAMING)); runCurrent()
        assertTrue(session.editOriginal(0, "corrected")); runCurrent()
        assertTrue(leased)
        input.events.single().send(SpeechInputEvent.Failed("interpret_decode")); runCurrent()
        assertEquals(Phase.INTERRUPTED, session.state.value.phase)
        assertEquals("interpret_decode", session.state.value.inputFailureCode)
        assertTrue(session.state.value.captions.single().awaitingRetranslation)
        assertFalse(session.state.value.captions.single().retranslating)
        assertTrue(session.editOriginal(0, "corrected again")); runCurrent()
        assertTrue(session.startLocal(translate = false)); runCurrent()
        assertEquals(Phase.PREPARING, session.state.value.phase)
        assertNull(session.state.value.inputFailureCode)
        release.complete(Unit); runCurrent()
        assertEquals(Phase.LISTENING, session.state.value.phase)
        assertFalse(leased)
        assertEquals(listOf("raw", "corrected"), requests)
        assertEquals("corrected again", session.state.value.captions.single().original)
        assertTrue(session.state.value.captions.single().awaitingRetranslation)
        session.end(); runCurrent()
    }

    @Test fun endCancelsPendingEditAndSavesCorrectedOriginalWithoutTranslation() = runTest {
        val input = Input()
        val records = mutableListOf<InterpretRecord>()
        var cancelled = false
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator {
            if (it.original == "corrected") {
                try { awaitCancellation() } finally { cancelled = true }
            } else "old translation"
        }, RecordSink { records += it; "id" })
        assertTrue(session.startLocal()); runCurrent()
        input.events.single().send(SpeechInputEvent.Final(0, "raw", LOCAL_STREAMING)); runCurrent()
        assertTrue(session.editOriginal(0, "corrected")); runCurrent()
        assertTrue(session.state.value.captions.single().retranslating)
        session.end(); runCurrent()
        assertTrue(cancelled)
        val record = records.single()
        val line = record.captions.single()
        assertEquals("corrected", line.original)
        assertTrue(line.edited)
        assertNull(line.translated)
        assertFalse(line.translationFailed)
        assertFalse(line.retranslating)
        assertEquals(line, session.state.value.captions.single())
        assertTrue(record.markdown().contains("未译 · 已手动校正"))
        assertFalse(record.markdown().contains("old translation"))
    }

    @Test fun endingWhilePausedSavesTheQueuedEditWithoutTranslation() = runTest {
        val input = Input()
        val requests = mutableListOf<String>()
        val records = mutableListOf<InterpretRecord>()
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator {
            requests += it.original
            "old translation"
        }, RecordSink { records += it; "id" })
        assertTrue(session.startLocal()); runCurrent()
        input.events.single().send(SpeechInputEvent.Final(0, "ASR original", LOCAL_STREAMING)); runCurrent()
        session.pause(); runCurrent()
        assertTrue(session.editOriginal(0, "corrected original")); runCurrent()
        assertTrue(session.state.value.captions.single().awaitingRetranslation)
        session.end(); runCurrent()
        val record = records.single()
        assertEquals(listOf("ASR original"), requests)
        assertEquals("corrected original", record.captions.single().original)
        assertNull(record.captions.single().translated)
        assertFalse(record.captions.single().awaitingRetranslation)
        assertTrue(record.markdown().contains("未译 · 已手动校正"))
        assertFalse(record.markdown().contains("ASR original"))
        assertFalse(record.markdown().contains("old translation"))
    }

    @Test fun recognitionOnlyEditReplacesOriginalWithoutCreatingQueuedWork() = runTest {
        val input = Input()
        val requests = mutableListOf<String>()
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator {
            requests += it.original
            "translation"
        }, RecordSink { "id" })
        assertTrue(session.startLocal(translate = false)); runCurrent()
        val original = "x".repeat(Subtitle.MAX_EDIT_CHARS + 1)
        input.events.single().send(SpeechInputEvent.Final(0, original, LOCAL_STREAMING)); runCurrent()
        assertEquals(original, session.state.value.captions.single().original) // Live ASR keeps its original limit.
        val corrected = "y".repeat(Subtitle.MAX_EDIT_CHARS)
        assertTrue(session.editOriginal(0, " $corrected ")); runCurrent()
        val line = session.state.value.captions.single()
        assertEquals(corrected, line.original)
        assertTrue(line.edited)
        assertNull(line.translated)
        assertFalse(line.translationFailed)
        assertFalse(line.retranslating)
        assertFalse(line.awaitingRetranslation)
        session.pause(); runCurrent()
        assertTrue(session.startLocal()); runCurrent()
        assertTrue(requests.isEmpty())
        session.end(); runCurrent()
    }

    @Test fun invalidRetranslationsMarkFailureWithoutDiscardingTheCorrection() = runTest {
        val input = Input()
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator {
            when (it.original) {
                "exception" -> error("synthetic")
                "blank" -> " \n  "
                "too long" -> "x".repeat(Subtitle.MAX_CHARS + 1)
                else -> "old translation"
            }
        }, RecordSink { "id" })
        assertTrue(session.startLocal()); runCurrent()
        input.events.single().send(SpeechInputEvent.Final(0, "raw", LOCAL_STREAMING)); runCurrent()
        for (text in listOf("exception", "blank", "too long")) {
            assertTrue(session.editOriginal(0, text))
            assertFalse(session.state.value.captions.single().translationFailed)
            runCurrent()
            val line = session.state.value.captions.single()
            assertEquals(text, line.original)
            assertTrue(line.translationFailed)
            assertFalse(line.retranslating)
            assertNull(line.translated)
        }
        session.end(); runCurrent()
    }

    @Test fun interruptionRevokesApprovalAndAudioAndRequiresManualReadmission() = runTest {
        val links = mutableListOf<Link>()
        val captures = mutableListOf<Channel<ByteArray>>()
        val cloud = CloudRoute("fixture.invalid", TranslationDirection(EN, ZH), LiveTranslateTransport {
            Link().also(links::add)
        }, CloudAudioInput { Channel<ByteArray>().also(captures::add).receiveAsFlow() })
        val session = InterpretSession(backgroundScope, { _, _ -> Input() }, Translator { "" }, RecordSink { "id" })
        val proposal = session.proposeCloud(cloud)!!
        assertTrue(proposal.message.contains(cloud.service))
        assertFalse(session.startCloud(cloud, null))
        assertTrue(links.isEmpty()); assertTrue(captures.isEmpty())
        assertTrue(session.startCloud(cloud, proposal))
        runCurrent()
        assertTrue(captures.isEmpty())
        val link = links.single()
        link.feed.send(CloudEvent.Ready); runCurrent()
        captures.single().send(byteArrayOf(1)); runCurrent()
        link.feed.send(CloudEvent.Caption(0, "hello", "你好", true)); runCurrent()
        val unsolicited = SpeechPcm(24_000, shortArrayOf(5))
        link.feed.send(CloudEvent.Audio(unsolicited)); runCurrent()
        assertArrayEquals(shortArrayOf(0), unsolicited.samples)
        assertEquals(Phase.LISTENING, session.state.value.phase)
        assertFalse(link.aborted)
        link.feed.send(CloudEvent.Caption(1, "late", "late", true)); runCurrent()
        assertEquals(listOf("hello", "late"), session.state.value.captions.map { it.original })
        assertFalse(session.editOriginal(0, "corrected cloud caption"))
        session.pause(); runCurrent()
        assertEquals(Phase.PAUSED, session.state.value.phase)
        assertTrue(link.aborted)
        assertEquals(listOf(1.toByte()), link.submitted)
        assertFalse(session.startCloud(cloud, proposal))
        val fresh = session.proposeCloud(cloud)!!
        assertTrue(session.startCloud(cloud, fresh)); runCurrent()
        links.last().feed.send(CloudEvent.Ready); runCurrent()
        assertTrue(links.last().submitted.isEmpty())
        session.end(); runCurrent()
    }

    @Test fun blockedTranslationCannotCrossRunBoundary() = runTest {
        val input = Input()
        val unblock = kotlinx.coroutines.CompletableDeferred<Unit>()
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator {
            if (it.original == "first") kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { unblock.await() }
            "译文"
        }, RecordSink { "id" })
        assertTrue(session.startLocal()); runCurrent()
        val old = input.events.single()
        old.send(SpeechInputEvent.Final(0, "first", LOCAL_STREAMING)); runCurrent()
        session.pause(); runCurrent()
        assertEquals(1, input.cancelled)
        assertEquals(Phase.PAUSED, session.state.value.phase)
        assertTrue(session.startLocal()); runCurrent()
        assertEquals(Phase.PREPARING, session.state.value.phase)
        unblock.complete(Unit); runCurrent()
        assertEquals(2, input.events.size)
        old.send(SpeechInputEvent.Final(1, "stale", LOCAL_STREAMING))
        input.events.last().send(SpeechInputEvent.Final(0, "new", LOCAL_STREAMING)); runCurrent()
        assertEquals(listOf("first", "new"), session.state.value.captions.map { it.original })
        assertEquals(listOf(null, "译文"), session.state.value.captions.map { it.translated })
        session.end(); runCurrent()
    }

    @Test fun japaneseRouteUsesTagBeforeScriptAndClearsEmptyOrCancelledDrafts() = runTest {
        val input = Input()
        val requests = mutableListOf<TranslationRequest>()
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator { requests += it; "译文" },
            RecordSink { "id" }, pair = InterpretationPair.ZH_JA)
        assertTrue(session.startLocal()); runCurrent()
        val feed = input.events.single()
        feed.send(SpeechInputEvent.Partial(0, "", LOCAL_SENSEVOICE, decoding = true)); runCurrent()
        assertTrue(session.state.value.captions.single().decoding)
        assertTrue(requests.isEmpty())
        feed.send(SpeechInputEvent.Partial(0, "", LOCAL_SENSEVOICE)); runCurrent()
        assertTrue(session.state.value.captions.isEmpty())
        feed.send(SpeechInputEvent.Final(1, "東京", LOCAL_SENSEVOICE, "<|ja|>")); runCurrent()
        feed.send(SpeechInputEvent.Final(2, "晚上好", LOCAL_SENSEVOICE)); runCurrent()
        feed.send(SpeechInputEvent.Partial(3, "", LOCAL_SENSEVOICE, decoding = true)); runCurrent()
        session.pause(); runCurrent()
        assertEquals(listOf(TranslationDirection(JA, ZH), TranslationDirection(ZH, JA)), requests.map { it.direction })
        assertEquals(listOf("東京", "晚上好"), session.state.value.captions.map { it.original })
        session.end(); runCurrent()
    }

    @Test fun scriptFallbackAndRouteSelection() {
        assertEquals(LOCAL_STREAMING, InterpretationPair.ZH_EN.recognition)
        assertEquals(LOCAL_SENSEVOICE, InterpretationPair.ZH_JA.recognition)
        assertEquals(LOCAL_SENSEVOICE, InterpretationPair.EN_JA.recognition)
        assertNull(InterpretationPair.ZH_RU.recognition)
        assertEquals(TranslationDirection(JA, ZH), InterpretationPair.ZH_JA.direction("東京です"))
        assertEquals(TranslationDirection(ZH, JA), InterpretationPair.ZH_JA.direction("東京"))
        assertEquals(TranslationDirection(JA, EN), InterpretationPair.EN_JA.direction("東京"))
        assertEquals(TranslationDirection(EN, ZH), InterpretationPair.ZH_EN.direction("Good morning"))
        assertEquals(TranslationDirection(RU, EN), InterpretationPair.EN_RU.direction("Привет, Jim"))
        assertTrue(TranslationRequest("hi", TranslationDirection(EN, RU), emptyList()).prompt().contains("俄语 (ru)"))
    }

    @Test fun cloudProposalCannotAuthorizeAnotherRouteOrSessionOrSurviveTakingLocalRoute() = runTest {
        var out = 0
        val transport = LiveTranslateTransport { out++; Link() }
        val pcm = CloudAudioInput { out++; error("must not be used") }
        val first = CloudRoute("a.invalid", TranslationDirection(EN, ZH), transport, pcm)
        val second = CloudRoute("b.invalid", TranslationDirection(EN, ZH), transport, pcm)
        val record = RecordSink { "id" }
        val s1 = InterpretSession(backgroundScope, { _, _ -> Input() }, Translator { "" }, record)
        val s2 = InterpretSession(backgroundScope, { _, _ -> Input() }, Translator { "" }, record)
        val consent = s1.proposeCloud(first)
        assertFalse(s1.startCloud(second, consent))
        assertFalse(s2.startCloud(first, consent))
        assertTrue(s1.startLocal()); runCurrent()
        s1.pause(); runCurrent()
        assertEquals(Phase.PAUSED, s1.state.value.phase)
        assertFalse(s1.startCloud(first, consent))
        assertEquals(0, out)
        s1.end(); runCurrent()
    }

    @Test fun connectionFailureAllowsManualLocalAndDeadlineSavesOnce() = runTest {
        val input = Input()
        val records = mutableListOf<InterpretRecord>()
        val link = Link()
        val events = mutableListOf<SessionEvent>()
        val cloud = CloudRoute("fixture.invalid", TranslationDirection(EN, ZH), LiveTranslateTransport { link },
            CloudAudioInput { error("must not capture") })
        val session = InterpretSession(backgroundScope, { _, _ -> input }, Translator { "译" },
            RecordSink { records += it; "meeting-abc" }, limitMs = 500, wallMillis = { 123L })
        backgroundScope.launch { session.events.collect { events += it } }
        assertTrue(session.startCloud(cloud, session.proposeCloud(cloud))); runCurrent()
        link.feed.send(CloudEvent.Disconnected); runCurrent()
        assertTrue(events.contains(SessionEvent.ConnectionLost))
        assertTrue(session.startLocal()); runCurrent()
        input.events.single().send(SpeechInputEvent.Final(0, "one", LOCAL_STREAMING)); runCurrent()
        advanceTimeBy(500); runCurrent()
        assertEquals(Phase.ENDED, session.state.value.phase)
        session.end(); runCurrent()
        assertEquals(listOf(InterpretRoute.CLOUD, InterpretRoute.LOCAL), records.single().routes)
        assertTrue(records.single().markdown().contains("译"))
        assertTrue(records.single().markdown().contains("en → zh"))
    }
}
