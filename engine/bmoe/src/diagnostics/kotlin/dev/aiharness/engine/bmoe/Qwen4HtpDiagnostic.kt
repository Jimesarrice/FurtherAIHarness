package dev.aiharness.engine.bmoe

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Diagnostic overlay only. No caller-supplied endpoints, prompts, environment or model selection. */
internal object Qwen4HtpDiagnostic {
    const val CACHE_MIB = 0 // Stream through shared slots without an expert cache.
    const val WORKSET_MIB = 1791L + 2304L + 64L + CACHE_MIB
    const val EXPERIMENT_MARGIN_MIB = 1024L // Host reserve, not a DSP capacity estimate.
    const val TOKENS = 16
    const val SEED = 42
    const val SAMPLE_MS = 250L
    const val START_MS = 240_000L
    const val REQUEST_MS = 60_000L
    const val PROBE = "Continue this list in English, one item per line, without commentary: red, orange, yellow, green, blue, indigo, violet,"
    const val HOST_NAME = "libq4qa-bmoe-hexagon.so"
    const val HOST_SHA = "bc1b320f5bdcd7d4da1be2a62a8718b1fdb282b55ca21b51719c94861842899d"
    const val DSP_NAME = "libggml-htp-v81.so"
    const val DSP_SHA = "11d9070aed50e64b03b676d394a811c0e60abf06d61c12f1ce69b515f1b81dc2"
    const val ASSET_DIR = "qwen4-htp-diagnostic"

    enum class Stop {
        BUSY, DEVICE, PAIR, PAYLOAD, ENDPOINT, RESOURCE_BASELINE, RESOURCE_SAMPLE, DSP_FAILURE,
        START, READY_IDENTITY, PROBE, EFFECTIVE_CACHE, CANCELLED, EXIT_UNCONFIRMED, COMPLETE,
    }
    data class Child(val pid: Long, val startTicks: Long)
    data class Step(val child: Child, val firstExclusive: Long, val lastInclusive: Long)
    data class Profile(val child: Child, val sequence: Long, val text: String)
    data class Usage(val prompt: Int, val completion: Int, val finish: String?) {
        fun normallyEnded() = prompt > 0 && completion in 1..TOKENS &&
            (finish == "stop" || finish == "length" && completion == TOKENS)
    }
    data class Host(val availableKiB: Long, val reserveMiB: Long, val low: Boolean, val severe: Boolean)

    class Submission {
        private val used = AtomicBoolean()
        fun claim() = used.compareAndSet(false, true)
    }

    enum class Phase { START, LOADING, READY, GENERATION, EXIT }
    data class Memory(
        val availableKiB: Long?, val vmHwmKiB: Long?, val rssKiB: Long?,
        val appPssKiB: Long?, val childPssKiB: Long?, val fastRpcKiB: Long?, val dspKiB: Long?,
    ) {
        fun values() = listOf(availableKiB, vmHwmKiB, rssKiB, appPssKiB, childPssKiB, fastRpcKiB, dspKiB)
    }
    data class PhaseMemory(val phase: Phase, val samples: Int, val extreme: List<Long?>, val unknown: List<Int>)
    class Samples {
        private val counts = IntArray(Phase.entries.size)
        private val extrema = Array(Phase.entries.size) { arrayOfNulls<Long>(7) }
        private val missing = Array(Phase.entries.size) { IntArray(7) }
        @Synchronized fun take(phase: Phase, memory: Memory) {
            val p = phase.ordinal
            counts[p]++
            memory.values().forEachIndexed { i, value ->
                if (value == null) missing[p][i]++ else {
                    val prior = extrema[p][i]
                    extrema[p][i] = if (prior == null) value else if (i == 0) minOf(prior, value) else maxOf(prior, value)
                }
            }
        }
        @Synchronized fun snapshot() = Phase.entries.map { PhaseMemory(it, counts[it.ordinal], extrema[it.ordinal].toList(), missing[it.ordinal].toList()) }
    }
    data class Observation(
        val child: Child?, val usage: Usage?, val cacheMiB: Int?, val cycles: Long?, val memory: List<PhaseMemory>,
        val stop: Stop?, val probeCompleted: Boolean = false,
    )
    data class Result(val stop: Stop, val observation: Observation? = null, val host: Host? = null)

    fun args(server: String, model: String, data: String, models: String, key: String, parentPid: Int): List<String> =
        listOf(server, "-m", model) + BmoePlanner.profileArgs(BmoeProfile.QWEN4_35B, CACHE_MIB) +
            listOf("--host", "127.0.0.1", "--port", BmoePlanner.PORT.toString(), "--data-dir", data,
                "--models-dir", models, "--chat-only", "--preview-network", "off", "--api-key-file", key,
                "--parent-pid", parentPid.toString(), "--llama-debug")

    fun environment(libDir: String, host: String, dspDir: String): Map<String, String> {
        require(host.startsWith('/') && dspDir.startsWith('/'))
        return mapOf("LD_LIBRARY_PATH" to libDir, "Q4_HTP_MODULE" to host, "ADSP_LIBRARY_PATH" to dspDir,
            "GGML_HEXAGON_DEVICES" to "HTP0", "GGML_HEXAGON_PROFILE" to "1")
    }

    fun reserveMiB(thresholdBytes: Long): Long = maxOf(1024L,
        thresholdBytes / 1048576 + (if (thresholdBytes % 1048576 != 0L) 1 else 0) + 256)

    fun startupFloorMiB(reserveMiB: Long) = WORKSET_MIB + EXPERIMENT_MARGIN_MIB + reserveMiB
    fun safeStart(host: Host) = safeRunning(host) && host.availableKiB >= startupFloorMiB(host.reserveMiB) * 1024L
    fun safeRunning(host: Host) = !host.low && !host.severe && host.reserveMiB in 1024L..1_048_576L &&
        host.availableKiB >= host.reserveMiB * 1024L

    private val projection = Regex("""ggml-hex: HTP0 profile-op MUL_MAT\|output\.weight x [^|]+ -> result_output\|2048:248320 x [^|]+ -> 248320:[0-9]+\|q5_K x f32 -> f32\|[^|]+\|[^|]+\|usec [0-9]+ cycles ([0-9]+) start [0-9]+ mhz [0-9]+(?:\.[0-9]+)?""")
    private val answer = Regex("""bmoe: answer: ([0-9]+) tokens at .+, prompt ([0-9]+) tokens prefilled in .+""")
    private val streaming = Regex("""bmoe: expert streaming ON\s+n_expert=256 o_direct=[01] io_threads=4 cache=([0-9]+) MiB shards=2""")
    private val session = Regex("""ggml-hex: HTP0 new session : session-id [0-9]+ domain-id [0-9]+ uri (\S+) handle 0x([0-9a-fA-F]+)""")

    fun effectiveCache(lines: List<Profile>, child: Child): Int? = lines.asSequence().filter { it.child == child }
        .mapNotNull { streaming.matchEntire(it.text)?.groupValues?.get(1)?.toIntOrNull() }.distinct().toList().singleOrNull()

    fun readyV81(lines: List<Profile>, child: Child, dspPath: String): Boolean {
        val ready = lines.filter { it.child == child }.mapNotNull { session.matchEntire(it.text) }.singleOrNull() ?: return false
        val uri = ready.groupValues[1]
        val module = uri.substringBefore('?').removePrefix("file://").replace(Regex("^/+"), "/")
        return uri.startsWith("file://") && module == dspPath &&
            uri.substringAfter('?', "").split('&').take(2) == listOf("htp_iface_skel_handle_invoke", "_modver=1.0") &&
            ready.groupValues[2].any { it != '0' }
    }

    private val dspFailures = listOf(
        "failed to load", "failed to dlsym", "failed to open session", "failed to start session",
        "failed to create dspqueue", "failed to reserve new session",
        "failed to enable profiling", "failed to enable unsigned PD", "buffer mapping failed",
        "failed to allocate", "failed to query HTP version", "dspcall : dsp-rsp", "dspcall : bad response",
        "dspqueue_create failed", "dspqueue_export failed", "dspqueue_read failed", "dspqueue_write failed",
        "dsp-error", "possibly out of IOVA space", "exceeds max_vmem",
    )
    fun dspFailure(text: String): Boolean =
        ((text.startsWith("ggml-hex: ") || text.contains(" GGML_ABORT: ggml-hex: ")) && dspFailures.any(text::contains)) ||
            text.contains("Could not load the Hexagon backend from ") ||
            text.contains("The Hexagon backend did not register HTP0")

    private fun requestLines(lines: List<Profile>, step: Step): List<Profile>? =
        lines.filter { it.child == step.child && it.sequence > step.firstExclusive && it.sequence <= step.lastInclusive }
            .takeUnless { it.zipWithNext().any { (a, b) -> a.sequence >= b.sequence } }

    /** A completed native op can be observed even if HTTP later fails. Stop at a native failure or summary. */
    fun projectionCycles(lines: List<Profile>, step: Step): Long? = requestLines(lines, step)?.asSequence()
        ?.takeWhile { !answer.matches(it.text) && !dspFailure(it.text) }
        ?.mapNotNull { projection.matchEntire(it.text)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { c -> c > 0 } }
        ?.maxOrNull()

    fun completedProbe(lines: List<Profile>, step: Step, usage: Usage): Boolean {
        val summary = requestLines(lines, step)?.mapNotNull { answer.matchEntire(it.text) }?.singleOrNull() ?: return false
        return usage.normallyEnded() && summary.groupValues[1].toIntOrNull() == usage.completion &&
            summary.groupValues[2].toIntOrNull() == usage.prompt
    }

    interface Run {
        fun host(): Host?
        suspend fun start(): Session
    }
    interface Session {
        suspend fun once(): Observation
        suspend fun stopAndConfirm(): Boolean
        fun finalObservation(observation: Observation): Observation = observation
    }
    class Refused(val reason: Stop) : IllegalStateException(reason.name)

    suspend fun probe(run: Run): Result {
        val host = run.host()
        if (host == null || !safeStart(host)) return Result(Stop.RESOURCE_BASELINE, host = host)
        val session = try { run.start() } catch (e: Refused) { return Result(e.reason, host = host) }
        var exited: Boolean
        val observed = try { session.once() } catch (e: Refused) {
            Observation(null, null, null, null, emptyList(), e.reason)
        } finally {
            exited = withContext(NonCancellable) { session.stopAndConfirm() }
        }
        val final = session.finalObservation(observed)
        val stop = when {
            !exited -> Stop.EXIT_UNCONFIRMED
            final.stop != null -> final.stop
            final.cacheMiB != CACHE_MIB -> Stop.EFFECTIVE_CACHE
            !final.probeCompleted -> Stop.PROBE
            else -> Stop.COMPLETE
        }
        return Result(stop, final, host)
    }
}
