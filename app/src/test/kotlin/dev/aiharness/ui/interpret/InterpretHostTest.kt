package dev.aiharness.ui.interpret

import dev.aiharness.feature.interpret.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InterpretHostTest {
    private inner class Fixture(scope: TestScope, cloud: CloudRoute? = null,
        memory: InterpretMemoryPlan = InterpretMemoryPlan.UNCHECKED, senseVoiceReady: Boolean = false,
        private val block: suspend (Subtitle) -> Unit = {}) {
        val page = Any()
        val requests = mutableListOf<String>()
        var captures = 0
        var releases = 0
        var cloudConnections = 0
        var sessions = 0
        private val testScope = scope
        val spoken = mutableListOf<Pair<Int, Phase>>()
        val edits = mutableListOf<Pair<Int, String>>()
        val warmingRecognizers = mutableListOf<InterpretationPair?>()
        val played = mutableListOf<Short>()
        var synthesesFinished = 0
        var playbackStopped = 0
        val host = InterpretHost(scope.backgroundScope, { _, _ ->
            sessions++
            object : InterpretSessionPort {
                override val state = MutableStateFlow(SessionState())
                private var open = false
                private var proposal: CloudProposal? = null
                private val core = InterpretSession(scope.backgroundScope, { _, _ -> error("Unexpected real capture") },
                    Translator { null }, RecordSink { "synthetic" },
                    wallMillis = { scope.testScheduler.currentTime })

                override suspend fun propose(route: CloudRoute) = core.proposeCloud(route).also { proposal = it }
                override suspend fun dismiss(proposal: CloudProposal) { core.dismissCloudProposal(proposal); this.proposal = null }
                override suspend fun start(choice: RunChoice, translate: Boolean): Boolean {
                    val mode = if (choice is RunChoice.Cloud) {
                        if (choice.proposal !== proposal) return false
                        proposal = null
                        cloudConnections++
                        InterpretRoute.CLOUD
                    } else InterpretRoute.LOCAL
                    open = true
                    captures++
                    state.value = state.value.copy(phase = Phase.LISTENING, route = mode, interruption = null)
                    return true
                }
                override suspend fun pause() { release(); state.value = state.value.copy(phase = Phase.PAUSED) }
                override suspend fun edit(sequence: Int, text: String): Boolean {
                    edits += sequence to text
                    val line = state.value.captions.firstOrNull { it.sequence == sequence } ?: return false
                    state.value = state.value.copy(captions = state.value.captions.map {
                        if (it === line) it.copy(original = text, translated = null, edited = true) else it
                    })
                    return true
                }
                override fun end() { release(); state.value = state.value.copy(phase = Phase.ENDED, recordId = "meeting-test") }
                fun interrupt(reason: InterruptReason) {
                    release(); state.value = state.value.copy(phase = Phase.INTERRUPTED, interruption = reason)
                }
                private fun release() { if (open) { open = false; releases++ } }
            }.also { port ->
                interrupt = { port.interrupt(it) }
                captions = { lines -> port.state.value = port.state.value.copy(captions = lines.toList()) }
            }
        }, PinnedCloudRoutes(alternate = cloud?.let { pinned -> { _: InterpretationPair -> pinned } }), { requests += it },
            { memory }, { senseVoiceReady }, CaptionSpeech(scope.backgroundScope, { line, phase, _, warming ->
                warmingRecognizers += warming
                spoken += line.sequence to phase
                try { block(line) } finally { synthesesFinished++ }
                SpeechPcm(24_000, shortArrayOf(line.sequence.toShort()))
            }, { pcm ->
                played += pcm.samples.first()
                try { awaitCancellation() } finally { playbackStopped++ }
            }))
        lateinit var interrupt: (InterruptReason) -> Unit
        lateinit var captions: (Array<out Subtitle>) -> Unit
        init { host.attach(page); scope.runCurrent() }
        fun start() { host.start(page); testScope.runCurrent() }
        suspend fun promote() { assertTrue(host.promote(requests.last())); testScope.runCurrent() }
    }

    private fun caption(sequence: Int) = Subtitle(sequence, "SYNTHETIC_ORIGINAL", "SYNTHETIC_TRANSLATION", true, 0,
        InterpretRoute.LOCAL, InterpretationPair.ZH_EN.defaultDirection)

    @Test fun `caption speech is manual and can be replaced and stopped while listening or after pause and end`() = runTest {
        val f = Fixture(this)
        assertTrue(f.host.state.value.canStart)
        f.start(); f.promote()
        f.captions(arrayOf(caption(1), caption(2))); runCurrent()
        assertTrue(f.spoken.isEmpty())
        f.host.speak(f.page, 1); runCurrent()
        assertEquals(listOf(1 to Phase.LISTENING), f.spoken)
        assertEquals(Phase.LISTENING, f.host.state.value.session.phase)
        assertEquals(listOf<Short>(1), f.played)
        f.host.speak(f.page, 2); runCurrent()
        assertEquals(listOf<Short>(1, 2), f.played)
        assertEquals(1, f.playbackStopped)
        f.host.speak(f.page, 2); runCurrent()
        assertNull(f.host.captionSpeech.value.sequence)
        assertEquals(2, f.playbackStopped)
        f.host.pause(f.page); runCurrent()
        f.host.speak(f.page, 1); runCurrent()
        assertEquals(1 to Phase.PAUSED, f.spoken.last())
        f.host.stop(f.page); runCurrent()
        f.host.speak(f.page, 2); runCurrent()
        assertEquals(2 to Phase.ENDED, f.spoken.last())
        f.host.leave(f.page); runCurrent()
        assertNull(f.host.captionSpeech.value.sequence)
        assertEquals(4, f.playbackStopped)
    }

    @Test fun `only current page can edit and accepted edits stop playback for that caption`() = runTest {
        val f = Fixture(this)
        f.start(); f.promote()
        f.captions(arrayOf(caption(1), caption(2))); runCurrent()
        f.host.speak(f.page, 1); runCurrent()
        f.host.edit(Any(), 1, "wrong page"); runCurrent()
        assertTrue(f.edits.isEmpty())
        assertEquals(1, f.host.captionSpeech.value.sequence)
        f.host.edit(f.page, 2, "corrected second caption"); runCurrent()
        assertEquals(1, f.host.captionSpeech.value.sequence)
        f.host.edit(f.page, 1, "corrected first caption"); runCurrent()
        assertEquals(listOf(2 to "corrected second caption", 1 to "corrected first caption"), f.edits)
        assertEquals(1, f.playbackStopped)
        assertNull(f.host.captionSpeech.value.sequence)

        f.host.edit(f.page, 1, "stale queued edit")
        f.host.leave(f.page)
        runCurrent()
        assertEquals(2, f.edits.size)
    }

    @Test fun `editing a caption cancels its pending speech synthesis`() = runTest {
        val f = Fixture(this) { awaitCancellation() }
        f.start(); f.promote()
        f.captions(arrayOf(caption(1))); runCurrent()
        f.host.speak(f.page, 1); runCurrent()
        assertTrue(f.host.captionSpeech.value.loading)
        f.host.edit(f.page, 1, "corrected"); runCurrent()
        assertEquals(1, f.synthesesFinished)
        assertNull(f.host.captionSpeech.value.sequence)
        assertTrue(f.played.isEmpty())
        assertEquals(0, f.releases)
    }

    @Test fun `old caption playback on resume reserves recognizer memory until a new caption arrives`() = runTest {
        val f = Fixture(this)
        f.start(); f.promote()
        f.captions(arrayOf(caption(1))); runCurrent()
        f.host.pause(f.page); runCurrent()
        f.start(); f.promote()
        f.host.speak(f.page, 1); runCurrent()
        assertEquals(InterpretationPair.ZH_EN, f.warmingRecognizers.single())
        f.captions(arrayOf(caption(1), caption(2))); runCurrent()
        f.host.speak(f.page, 2); runCurrent()
        assertNull(f.warmingRecognizers.last())
    }

    @Test fun `pending caption synthesis is cancellable without stopping capture`() = runTest {
        val f = Fixture(this) { if (it.sequence == 1) awaitCancellation() }
        f.start(); f.promote()
        f.captions(arrayOf(caption(1))); runCurrent()
        f.host.speak(f.page, 1); runCurrent()
        assertTrue(f.host.captionSpeech.value.loading)
        f.captions(arrayOf(caption(1), caption(2))); runCurrent()
        assertEquals(2, f.host.state.value.session.captions.size)
        f.host.speak(f.page, 1); runCurrent()
        assertEquals(1, f.synthesesFinished)
        assertNull(f.host.captionSpeech.value.sequence)
        assertTrue(f.played.isEmpty())
        assertEquals(1, f.captures)
        assertEquals(0, f.releases)
    }

    @Test fun `a refused memory check is reported beside the caption without playing`() = runTest {
        val f = Fixture(this) { throw CaptionSpeechException(CaptionSpeechProblem.LOW_MEMORY) }
        f.start(); f.promote()
        f.captions(arrayOf(caption(1))); runCurrent()
        f.host.speak(f.page, 1); runCurrent()
        assertEquals(CaptionSpeechState(1, problem = CaptionSpeechProblem.LOW_MEMORY), f.host.captionSpeech.value)
        assertTrue(f.played.isEmpty())
    }

    @Test fun `japanese requires SenseVoice assets and Russian is unavailable`() = runTest {
        val f = Fixture(this)
        f.host.configure(f.page, SessionOptions(pair = InterpretationPair.ZH_JA)); runCurrent()
        assertEquals(ListeningAvailability.SENSEVOICE_MISSING, f.host.state.value.listening)
        f.start()
        assertTrue(f.requests.isEmpty())
        f.host.configure(f.page, SessionOptions(pair = InterpretationPair.ZH_RU)); runCurrent()
        assertEquals(ListeningAvailability.UNSUPPORTED, f.host.state.value.listening)
        f.start()
        assertTrue(f.requests.isEmpty())
        val installed = Fixture(this, senseVoiceReady = true)
        installed.host.configure(installed.page, SessionOptions(pair = InterpretationPair.EN_JA)); runCurrent()
        assertEquals(ListeningAvailability.READY, installed.host.state.value.listening)
        installed.start(); installed.promote()
        assertEquals(1, installed.captures)
    }

    @Test fun `interrupted capture stops foreground and continuing requires a fresh foreground request`() = runTest {
        val f = Fixture(this)
        f.start(); f.promote()
        f.interrupt(InterruptReason.INPUT_FAILED); runCurrent()
        assertEquals(Phase.INTERRUPTED, f.host.state.value.session.phase)
        assertNull(f.host.foreground.value)
        assertEquals(1, f.releases)
        assertTrue(f.host.state.value.canStart)
        f.host.start(f.page); runCurrent(); f.promote()
        assertEquals(2, f.requests.size)
        assertEquals(2, f.captures)
        assertEquals(1, f.sessions)
    }

    @Test fun `cloud cancel never requests foreground connects or collects`() = runTest {
        val cloud = CloudRoute("Synthetic recipient", InterpretationPair.ZH_EN.defaultDirection,
            LiveTranslateTransport { error("Unexpected connection") }, CloudAudioInput { error("Unexpected audio") })
        val f = Fixture(this, cloud)
        f.host.configure(f.page, SessionOptions(route = RouteChoice.ALTERNATE_CLOUD))
        f.start()
        assertTrue(f.host.state.value.proposal!!.message.contains("Synthetic recipient"))
        f.host.cancelCloud(f.page); runCurrent()
        assertNull(f.host.state.value.proposal)
        assertTrue(f.requests.isEmpty())
        assertEquals(0, f.cloudConnections)
        assertEquals(0, f.captures)
    }

    @Test fun `unavailable cloud routes cannot start`() = runTest {
        val f = Fixture(this)
        assertFalse(f.host.state.value.liveAvailable)
        assertFalse(f.host.state.value.alternateAvailable)
        f.host.configure(f.page, SessionOptions(route = RouteChoice.LIVE_CLOUD)); f.start()
        assertTrue(f.requests.isEmpty())
    }

    @Test fun `foreground status never includes captions and stops on end pause or interrupt`() {
        val caption = Subtitle(0, "SYNTHETIC_ORIGINAL", "SYNTHETIC_TRANSLATION", true, 0, InterpretRoute.LOCAL, InterpretationPair.ZH_EN.defaultDirection)
        for (phase in Phase.entries) {
            val state = SessionState(phase, captions = listOf(caption))
            assertEquals(interpretNotificationStatus(phase), interpretNotificationStatus(state.phase))
            assertFalse(interpretNotificationStatus(state.phase).toString().contains("SYNTHETIC"))
        }
        assertNull(interpretNotificationStatus(Phase.ENDED))
        assertNull(interpretNotificationStatus(Phase.INTERRUPTED))
        assertNull(interpretNotificationStatus(Phase.PAUSED))
    }

    @Test fun `page exit releases capture and excludes concurrent page requests`() = runTest {
        val f = Fixture(this)
        f.start(); f.promote()
        val second = Any()
        f.host.attach(second); f.host.start(second); runCurrent()
        assertEquals(1, f.requests.size)
        f.host.leave(f.page); runCurrent()
        assertEquals(1, f.releases)
        assertNull(f.host.foreground.value)
    }

    @Test fun `a late service request after navigation cannot start capture`() = runTest {
        val f = Fixture(this)
        f.start(); f.host.leave(f.page); runCurrent()
        assertFalse(f.host.promote(f.requests.single()))
        assertEquals(0, f.captures)
    }

    @Test fun `after cloud disconnect user can continue locally without reconnecting`() = runTest {
        val cloud = CloudRoute("Synthetic recipient", InterpretationPair.ZH_EN.defaultDirection,
            LiveTranslateTransport { error("Unexpected connection") }, CloudAudioInput { error("Unexpected audio") })
        val f = Fixture(this, cloud)
        f.host.configure(f.page, SessionOptions(route = RouteChoice.ALTERNATE_CLOUD))
        f.start()
        f.host.confirmCloud(f.page, f.host.state.value.proposal!!); runCurrent(); f.promote()
        f.interrupt(InterruptReason.CONNECTION_LOST); runCurrent()
        f.host.start(f.page, localFallback = true); runCurrent(); f.promote()
        assertEquals(1, f.cloudConnections)
        assertEquals(2, f.captures)
        assertEquals(InterpretRoute.LOCAL, f.host.state.value.session.route)
    }
}
