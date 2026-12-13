package dev.aiharness.engine.bmoe

import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.engine.bmoe.Qwen4HtpDiagnostic as D
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Qwen4HtpDiagnosticTest {
    private val child = D.Child(101, 992)
    private val stale = D.Child(101, 991) // PID reuse is not an identity match.
    private val usage = D.Usage(39, 12, "stop")
    private val profile = "ggml-hex: HTP0 profile-op MUL_MAT|output.weight x result_norm -> result_output|2048:248320 x 2048:1 -> 248320:1|q5_K x f32 -> f32|176:1408 x 4:8192 -> 4:993280|hvx-tiled nhvx 8 vtcm 7366656|usec 5531 cycles 10727282 start 1964976607 mhz 1939.5"
    private val answer = "bmoe: answer: 12 tokens at 3.3 tok/s, prompt 39 tokens prefilled in 5.4 s (7 tok/s, 3715 MiB read), context 51 tokens"
    private val path = "/data/user/0/test/no_backup/attempt-1/dsp-v81/${D.DSP_NAME}"
    private val session = "ggml-hex: HTP0 new session : session-id 0 domain-id 100000 uri file:///$path?htp_iface_skel_handle_invoke&_modver=1.0&_dom=nsp1000&_session=0 handle 0xb400007cff88d6d0"
    private val host = D.Host(6207L * 1024, 1024, low = false, severe = false)

    private fun line(sequence: Long, text: String, id: D.Child = child) = D.Profile(id, sequence, text)

    @Test fun fixedHtpLaunchAndOneSubmission() {
        val args = D.args("server", "first", "data", "pair", "keyfile", 7)
        mapOf("--host" to "127.0.0.1", "--port" to "8766", "--ctx-size" to "2048", "--ubatch" to "16",
            "--preview-network" to "off", "--cache-mb" to "0", "--row-stream-mb" to "64", "--api-key-file" to "keyfile",
            "--parent-pid" to "7").forEach { (k, v) ->
            assertEquals(1, args.count { it == k }); assertEquals(v, args[args.indexOf(k) + 1])
        }
        assertTrue(args.containsAll(listOf("--chat-only", "--llama-debug", "--no-auto")))
        assertFalse(args.any { it in listOf("--npu-wide", "0.0.0.0") })
        assertEquals(mapOf("LD_LIBRARY_PATH" to "/base", "Q4_HTP_MODULE" to "/host", "ADSP_LIBRARY_PATH" to "/dsp",
            "GGML_HEXAGON_DEVICES" to "HTP0", "GGML_HEXAGON_PROFILE" to "1"), D.environment("/base", "/host", "/dsp"))
        assertThrows(IllegalArgumentException::class.java) { D.environment("/base", "relative", "/dsp") }
        val submission = D.Submission()
        assertTrue(submission.claim())
        assertFalse(submission.claim())
    }

    @Test fun sameChildMustSelectPrivateV81AndEffectiveZeroCache() {
        assertTrue(D.readyV81(listOf(line(2, session)), child, path))
        assertFalse(D.readyV81(listOf(line(2, session, stale)), child, path))
        listOf(session.replace("attempt-1", "attempt-2"), session.replace("v81", "v79"),
            session.replace("HTP0", "HTP1"), session.replace("b400007cff88d6d0", "0"),
            session.replace("_modver=1.0", "_modver=2.0"), "Qwen4 vocabulary projection requested on HTP0").forEach {
            assertFalse(it, D.readyV81(listOf(line(2, it)), child, path))
        }
        assertFalse(D.readyV81(listOf(line(2, session), line(3, session)), child, path))
        val cache = "bmoe: expert streaming ON  n_expert=256 o_direct=1 io_threads=4 cache=0 MiB shards=2"
        assertEquals(0, D.effectiveCache(listOf(line(3, cache)), child))
        assertNull(D.effectiveCache(listOf(line(3, cache, stale)), child))
        assertNull(D.effectiveCache(listOf(line(3, cache), line(4, cache.replace("cache=0", "cache=1536"))), child))
    }

    @Test fun exactNativeRequestWindowAndNormalFinishAreIndependent() {
        val step = D.Step(child, 10, 20)
        val op = line(12, profile)
        val done = line(18, answer)
        val failure = "ggml-hex: HTP0 failed to start session"
        val good = listOf(op, done)
        assertEquals(10727282L, D.projectionCycles(good, step))
        assertTrue(D.completedProbe(good, step, usage)) // Valid shorter stop.
        assertTrue(D.completedProbe(listOf(done), step, usage)) // No operator evidence.
        assertEquals(10727282L, D.projectionCycles(listOf(op), step)) // No HTTP/native completion.
        assertEquals(10727282L, D.projectionCycles(listOf(op, line(13, failure)), step))
        assertNull(D.projectionCycles(listOf(line(11, failure), op), step))
        assertTrue(D.dspFailure(failure))
        assertTrue(D.dspFailure("ggml-hex: HTP0 failed to open session with absolute path : uri x error 0x7"))
        assertTrue(D.dspFailure("bmoe: Could not load the Hexagon backend from x"))
        assertFalse(D.dspFailure("other-app: HTP0 failed to start session"))
        assertFalse(D.completedProbe(listOf(op), step, usage))
        assertFalse(D.completedProbe(good, step, usage.copy(prompt = 38)))
        assertFalse(D.completedProbe(good, step, usage.copy(finish = "length")))
        assertFalse(D.completedProbe(good, step, usage.copy(finish = null)))
        assertFalse(D.completedProbe(listOf(op, done, line(19, answer)), step, usage))
        assertTrue(D.Usage(39, 16, "length").normallyEnded())
        assertFalse(D.Usage(39, 17, "stop").normallyEnded())
        val rejected = listOf(
            line(12, profile, stale), line(10, profile), line(21, profile), line(19, profile),
            line(12, "Qwen4 vocabulary projection requested on HTP0"), line(12, "READY"),
            line(12, profile.replace("10727282", "0")), line(12, profile.replace("output.weight", "other.weight")),
            line(12, profile.replace("HTP0", "HTP1")), line(12, profile.replace("MUL_MAT", "OPBATCH")),
        )
        rejected.forEach { assertNull(it.text, D.projectionCycles(listOf(it, done).sortedBy { p -> p.sequence }, step)) }
    }

    @Test fun hostStartAndLiveReserveBoundaries() = runBlocking {
        assertEquals(4159L, D.WORKSET_MIB)
        assertEquals(6207L, D.startupFloorMiB(1024))
        assertEquals(1024L, D.reserveMiB(768L * 1048576))
        val raised = D.reserveMiB(768L * 1048576 + 1)
        assertEquals(1025L, raised)
        assertFalse(D.safeStart(host.copy(reserveMiB = raised)))
        assertTrue(D.safeStart(host.copy(reserveMiB = raised, availableKiB = 6208L * 1024)))
        val edge = host.copy(availableKiB = 1024L * 1024)
        assertTrue(D.safeRunning(edge))
        assertFalse(D.safeRunning(edge.copy(availableKiB = edge.availableKiB - 1)))
        assertFalse(D.safeRunning(edge.copy(low = true)))
        assertFalse(D.safeRunning(edge.copy(severe = true)))
        for (rejected in listOf(null, host.copy(availableKiB = host.availableKiB - 1), host.copy(low = true), host.copy(severe = true))) {
            val fake = Fake(reading = rejected)
            assertEquals(D.Stop.RESOURCE_BASELINE, D.probe(fake).stop)
            assertTrue(fake.events.isEmpty())
        }
    }

    @Test fun oneAttemptEvenWithoutOptionalCountersAndNoRetryAfterFailure() = runBlocking {
        val fake = Fake()
        val result = D.probe(fake)
        assertEquals(D.Stop.COMPLETE, result.stop)
        assertEquals(listOf("start", "submit", "exit"), fake.events)
        val ready = result.observation!!.memory.single { it.phase == D.Phase.READY }
        assertEquals(listOf(3900L, 2300L, 1500L, 750L, null, null, null), ready.extreme)
        assertEquals(listOf(0, 1, 1, 1, 2, 2, 2), ready.unknown)
        val failed = Fake(failure = D.Stop.DSP_FAILURE)
        val stopped = D.probe(failed)
        assertEquals(D.Stop.DSP_FAILURE, stopped.stop)
        assertEquals(100L, stopped.observation!!.cycles)
        assertFalse(stopped.observation.probeCompleted)
        assertEquals(listOf("start", "submit", "exit"), failed.events)
        val unproven = D.probe(Fake(cycles = null))
        assertEquals(D.Stop.COMPLETE, unproven.stop)
        assertNull(unproven.observation!!.cycles)
        val exit = D.probe(Fake(confirmed = false))
        assertEquals(D.Stop.EXIT_UNCONFIRMED, exit.stop)
        assertTrue(exit.observation!!.probeCompleted)
    }

    @Test fun cancellationCompletesCleanupBeforeLeaseRelease() = runBlocking {
        val pending = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val fake = Fake(probe = { entered.complete(Unit); pending.await() })
        val owner = BmoeProcessOwnership()
        val task = launch {
            LocalInferenceGuard.tryWithDeferredExclusive {
                owner.tryReserveAbsence()!!.use { D.probe(fake) }
            }
        }
        entered.await()
        assertNull(owner.tryReserveAbsence())
        assertNull(LocalInferenceGuard.tryWithDeferredExclusive { Unit })
        task.cancelAndJoin()
        assertEquals(listOf("start", "submit", "exit"), fake.events)
        owner.tryReserveAbsence()!!.close()
        LocalInferenceGuard.withLocal { assertNull(LocalInferenceGuard.tryWithDeferredExclusive { Unit }) }
    }

    private inner class Fake(
        private val reading: D.Host? = host,
        private val confirmed: Boolean = true,
        private val cycles: Long? = 100L,
        private val failure: D.Stop? = null,
        private val probe: suspend () -> Unit = {},
    ) : D.Run {
        val events = mutableListOf<String>()
        override fun host() = reading
        override suspend fun start(): D.Session {
            events += "start"
            return object : D.Session {
                override suspend fun once(): D.Observation {
                    events += "submit"
                    probe()
                    val memory = D.Samples()
                    memory.take(D.Phase.READY, D.Memory(4000, null, null, null, null, null, null))
                    memory.take(D.Phase.READY, D.Memory(3900, 2300, 1500, 750, null, null, null))
                    return D.Observation(child, usage.takeIf { failure == null }, 0, cycles, memory.snapshot(), failure,
                        probeCompleted = failure == null)
                }
                override suspend fun stopAndConfirm(): Boolean {
                    delay(1) // Cleanup must still run after cancellation.
                    events += "exit"
                    return confirmed
                }
            }
        }
    }
}
