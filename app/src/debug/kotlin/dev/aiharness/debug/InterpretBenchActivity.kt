package dev.aiharness.debug

import android.app.Activity
import android.app.ActivityManager
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.device.AppLocalChatModelSource
import dev.aiharness.device.MeetingRecorder
import dev.aiharness.device.Qwen3TtsService
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.interpret.InterpretMemoryBudget
import dev.aiharness.device.interpret.InterpretRuntime
import dev.aiharness.device.speech.InterpretPcmSource
import dev.aiharness.feature.interpret.InterpretSession
import dev.aiharness.feature.interpret.InterpretationPair
import dev.aiharness.feature.interpret.InterpretLanguage
import dev.aiharness.feature.interpret.TranslationDirection
import dev.aiharness.feature.interpret.Phase
import dev.aiharness.feature.interpret.RecordSink
import dev.aiharness.feature.interpret.SessionEvent
import dev.aiharness.feature.interpret.TranslationRequest
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@EntryPoint
@InstallIn(SingletonComponent::class)
interface InterpretBenchEntryPoint {
    fun models(): AppLocalChatModelSource
    fun assets(): SpeechAssets
    fun meeting(): MeetingRecorder
    fun tts(): Qwen3TtsService
    fun settings(): SettingsStore
    fun workspace(): RoomWorkspaceStore
}

/**
 * Debug-only bench: feeds recorded 16 kHz WAV files from files/bench through the real interpret
 * pipeline and records the memory each local model needs. Start it from adb:
 *   am start -n com.ruijiewl.furtherharness.debug/dev.aiharness.debug.InterpretBenchActivity --es stages all
 * Report: files/bench/report.md (also logged under AIH-BENCH).
 */
class InterpretBenchActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var view: TextView
    private val report = StringBuilder()
    private val started = SystemClock.elapsedRealtime()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = TextView(this).apply { setPadding(24, 24, 24, 24); textSize = 11f }
        setContentView(ScrollView(this).apply { addView(view) })
        val stages = (intent.getStringExtra("stages") ?: "all").split(',').toSet()
        val deps = EntryPointAccessors.fromApplication(applicationContext, InterpretBenchEntryPoint::class.java)
        scope.launch {
            try { run(deps, stages) } catch (e: Throwable) { line("FATAL ${e::class.java.simpleName}: ${e.message}") }
            finally {
                line("DONE")
                val dir = File(filesDir, "bench").apply { mkdirs() }
                File(dir, "report.md").writeText(report.toString())
            }
        }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun line(text: String) {
        val stamped = "[%7.1fs] %s".format((SystemClock.elapsedRealtime() - started) / 1000.0, text)
        Log.i(TAG, stamped)
        synchronized(report) { report.appendLine(stamped) }
        runOnUiThread { view.append(stamped + "\n") }
    }

    // ---- memory ----

    private data class Snap(val availMb: Long, val rssMb: Long, val pssMb: Long)

    private fun availMb(): Long {
        val info = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return info.availMem / MB
    }

    private fun rssMb(): Long = File("/proc/self/status").readLines()
        .firstOrNull { it.startsWith("VmRSS:") }?.filter { it.isDigit() }?.toLong()?.div(1024) ?: -1

    private fun snap() = Snap(availMb(), rssMb(), Debug.getPss() / 1024)

    /** Samples every 200 ms while [block] runs; reports peak RSS and lowest available memory. */
    private suspend fun <T> measured(stage: String, block: suspend () -> T): T {
        System.gc(); delay(1500)
        val before = snap()
        var peakRss = before.rssMb
        var minAvail = before.availMb
        val sampler = scope.launch {
            while (isActive) {
                peakRss = maxOf(peakRss, rssMb()); minAvail = minOf(minAvail, availMb()); delay(200)
            }
        }
        val result = try { block() } finally {
            peakRss = maxOf(peakRss, rssMb()); minAvail = minOf(minAvail, availMb())
            sampler.cancel()
        }
        val after = snap()
        line("MEM $stage before{avail=${before.availMb} rss=${before.rssMb} pss=${before.pssMb}} " +
            "after{avail=${after.availMb} rss=${after.rssMb} pss=${after.pssMb}} " +
            "peakRss=$peakRss (+${peakRss - before.rssMb}) minAvail=$minAvail (-${before.availMb - minAvail})")
        return result
    }

    // ---- audio ----

    private fun wav(name: String): ShortArray {
        val bytes = File(File(filesDir, "bench"), name).readBytes()
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = data.getInt(offset + 4)
            if (id == "fmt ") {
                check(data.getShort(offset + 10).toInt() == 1 && data.getInt(offset + 12) == 16_000 &&
                    data.getShort(offset + 22).toInt() == 16) { "$name must be 16 kHz mono PCM16" }
            }
            if (id == "data") return ShortArray(size / 2) { data.getShort(offset + 8 + it * 2) }
            offset += 8 + size + (size and 1)
        }
        error("$name has no data chunk")
    }

    /** Real-time 0.1 s chunks; after the file, silence until the run stops or [tailMs] passes. */
    private fun fileSource(pcm: ShortArray, tailMs: Long, inputDone: () -> Unit = {}) =
        InterpretPcmSource { allowed, stopped, consume ->
            val chunk = 1_600
            var index = 0
            val begin = SystemClock.elapsedRealtime()
            var sent = 0L
            val total = pcm.size + tailMs * 16
            while (allowed() && !stopped() && sent < total) {
                val part = ShortArray(chunk) { if (index + it < pcm.size) pcm[index + it] else 0 }
                index += chunk
                consume(part)
                sent += chunk
                if (sent >= pcm.size && sent - chunk < pcm.size) inputDone()
                val due = begin + sent / 16
                val wait = due - SystemClock.elapsedRealtime()
                if (wait > 0) delay(wait)
            }
        }

    // ---- stages ----

    private suspend fun run(deps: InterpretBenchEntryPoint, stages: Set<String>) {
        val all = "all" in stages
        val runtime = InterpretRuntime(applicationContext, deps.models(), deps.settings(), deps.assets(),
            deps.meeting(), deps.workspace(), deps.tts())
        line("device ${android.os.Build.MODEL} totalMem=${totalMb()}MB tier16=${LocalInferenceGuard.concurrentAllowed} " +
            "policy=${LocalInferenceGuard.policyDescription}")
        // Simulate the user tapping "继续" on the concurrency dialog, but record that it appeared.
        val consent = scope.launch {
            LocalInferenceGuard.confirmation.collect { id ->
                if (id != null) { line("FINDING concurrency consent dialog requested (id=$id); auto-accepting"); LocalInferenceGuard.respond(id, true) }
            }
        }
        withContext(Dispatchers.IO) { deps.models().unloadForMeeting() }
        measured("baseline") { delay(2000) }

        val zh = wav("zh.wav"); val en = wav("en.wav")
        val finals = mutableMapOf<TranslationDirection, MutableList<String>>()
        if (all || "asr" in stages) for ((pair, pcm) in listOf(TranslationDirection(InterpretLanguage.ZH, InterpretLanguage.EN) to zh, TranslationDirection(InterpretLanguage.EN, InterpretLanguage.ZH) to en)) {
            measured("asr-$pair") {
                val capture = runtime.input(fileSource(pcm, tailMs = 2_000)).invoke({ true }, false).start()
                capture.events.collect { event ->
                    when (event) {
                        is SpeechInputEvent.Partial -> Unit
                        is SpeechInputEvent.Final -> { line("ASR $pair final#${event.sentenceIndex}: ${event.text}"); finals.getOrPut(pair) { mutableListOf() } += event.text }
                        is SpeechInputEvent.Failed -> line("ASR $pair failed: ${event.code}")
                        SpeechInputEvent.Completed -> line("ASR $pair completed")
                    }
                }
            }
        }
        if (all || "translate" in stages) {
            val translator = runtime.translator()
            val samples = mapOf(
                TranslationDirection(InterpretLanguage.ZH, InterpretLanguage.EN) to (finals[TranslationDirection(InterpretLanguage.ZH, InterpretLanguage.EN)] ?: listOf("大家好，今天我们讨论下个季度的产品计划。")),
                TranslationDirection(InterpretLanguage.EN, InterpretLanguage.ZH) to (finals[TranslationDirection(InterpretLanguage.EN, InterpretLanguage.ZH)] ?: listOf("We will first review the sales numbers from last month.")),
            )
            measured("translate-2B") {
                for ((pair, texts) in samples) for (text in texts) {
                    val t0 = SystemClock.elapsedRealtime()
                    val out = try { translator.translate(TranslationRequest(text, pair, emptyList())) }
                        catch (e: Exception) { "ERROR ${e.message}" }
                    line("MT $pair ${SystemClock.elapsedRealtime() - t0}ms: $text => $out")
                }
            }
            withContext(Dispatchers.IO) { deps.models().unloadForMeeting() }
        }
        if (all || "tts" in stages) {
            val voice = listOf("vivian", "aiden", "base").firstOrNull { deps.tts().readyFor(it) }
            line("TTS voice=$voice ready(base)=${deps.tts().readyFor("base")}")
            if (voice != null) measured("tts-$voice") {
                for (text in listOf("各位早上好，我们先回顾上个月的销售数据。", "The second item is to make offline models more efficient.")) {
                    val t0 = SystemClock.elapsedRealtime()
                    val wav = try { deps.tts().synthesize(text, voice).size } catch (e: Exception) { line("TTS error ${e.message}"); 0 }
                    line("TTS ${SystemClock.elapsedRealtime() - t0}ms bytes=$wav: $text")
                }
            }
            withContext(Dispatchers.IO) { deps.models().unloadForMeeting() }
        }
        if (all || "pipeline" in stages) for ((pair, pcm) in listOf(TranslationDirection(InterpretLanguage.ZH, InterpretLanguage.EN) to zh, TranslationDirection(InterpretLanguage.EN, InterpretLanguage.ZH) to en)) {
            measured("pipeline-$pair") { pipeline(runtime, pair, pcm) }
            withContext(Dispatchers.IO) { deps.models().unloadForMeeting() }
        }
        consent.cancel()
    }

    private suspend fun pipeline(runtime: InterpretRuntime, pair: TranslationDirection, pcm: ShortArray) {
        var inputDoneAt = 0L
        val plan = InterpretMemoryBudget.measure(this)
        line("PIPE $pair memory plan $plan")
        val owner = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default)
        try {
            val session = InterpretSession(owner,
                runtime.input(fileSource(pcm, tailMs = 90_000) { inputDoneAt = SystemClock.elapsedRealtime() }),
                runtime.translator(), RecordSink { "bench" }, pair = InterpretationPair.ZH_EN)
            try {
                val t0 = SystemClock.elapsedRealtime()
                // Explicit benchmark request; production never synthesizes until a user taps.
                val playback = owner.launch {
                    val caption = session.state.first { state -> state.captions.any { it.translated != null } }
                        .captions.first { it.translated != null }
                    try {
                        val started = SystemClock.elapsedRealtime()
                        val audio = runtime.synthesizeCaption(caption, Phase.LISTENING, plan.translate)
                        line("PIPE $pair TTS ${SystemClock.elapsedRealtime() - started}ms samples=${audio.samples.size}")
                        audio.samples.fill(0)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { line("PIPE $pair TTS unavailable: ${e::class.simpleName}") }
                }
                owner.launch {
                    session.events.collect { event ->
                        val t = SystemClock.elapsedRealtime() - t0
                        when (event) {
                            is SessionEvent.Caption -> with(event.subtitle) {
                                if (final || original.isEmpty()) line("PIPE $pair +${t}ms #$sequence final=$final failed=$translationFailed orig=$original => $translated")
                            }
                            else -> line("PIPE $pair +${t}ms $event")
                        }
                    }
                }
                check(session.startLocal(plan.translate))
                // Wait until the file is done and every final line has a translation or failure, or 90 s pass.
                withTimeoutOrNull(120_000) {
                    while (true) {
                        delay(500)
                        val state = session.state.value
                        if (state.phase == Phase.INTERRUPTED || state.phase == Phase.ENDED) { line("PIPE $pair phase=${state.phase} ${state.interruption}"); break }
                        val settled = state.captions.all { !it.final || it.translated != null || it.translationFailed }
                        if (inputDoneAt > 0 && SystemClock.elapsedRealtime() - inputDoneAt > 5_000 && settled) break
                    }
                } ?: line("PIPE $pair TIMEOUT waiting for translations")
                if (plan.translate && session.state.value.captions.any { it.translated != null }) {
                    withTimeoutOrNull(90_000) { playback.join() }
                }
                playback.cancel()
                val state = session.state.value
                line("PIPE $pair captions=${state.captions.size} finals=${state.captions.count { it.final }} " +
                    "translated=${state.captions.count { it.translated != null }} failed=${state.captions.count { it.translationFailed }}")
                state.captions.filter { !it.final }.forEach { line("PIPE $pair unfinished #${it.sequence}: ${it.original}") }
            } finally {
                withContext(NonCancellable) {
                    session.end()
                    // A cancelled owner already stops capture and cannot run the asynchronous end.
                    if (owner.isActive) delay(3000)
                }
            }
        } finally {
            owner.cancel()
        }
    }

    private fun totalMb(): Long {
        val info = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return info.totalMem / MB
    }

    private companion object {
        const val TAG = "AIH-BENCH"
        const val MB = 1024L * 1024L
    }
}
