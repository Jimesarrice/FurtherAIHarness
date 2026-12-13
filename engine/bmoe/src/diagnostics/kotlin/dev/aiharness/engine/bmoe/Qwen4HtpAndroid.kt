package dev.aiharness.engine.bmoe

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.PowerManager
import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.system.Os
import dev.aiharness.engine.bmoe.Qwen4HtpDiagnostic as D
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import kotlinx.serialization.json.*

/** Must be instantiated only by the existing BmoeServerManager while holding both exclusive leases. */
internal class Qwen4HtpAndroid(private val context: Context, private val owner: BmoeProcessOwnership, private val server: File) {
    private val app = context.applicationInfo
    private val nativeDir = File(app.nativeLibraryDir)
    private val am = context.getSystemService(ActivityManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val pairRoot = File(context.filesDir, Qwen4Model.ROOT_DIRECTORY)
    private val loopback = "http://127.0.0.1:${BmoePlanner.PORT}"
    private val appPid = AndroidProcess.myPid()
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .connectTimeout(2, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private val reportName = "last-report.txt"
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    suspend fun run(): String {
        checkD(Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL.equals("SM8850", true) &&
            AndroidProcess.is64Bit() && context.packageName == "com.ruijiewl.furtherharness.debug" &&
            (app.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0, D.Stop.DEVICE)
        checkD(BmoeServerManager.qwen4RuntimeError(context) == null, D.Stop.PAYLOAD)
        val pair = Qwen4Model.files.ready(pairRoot) ?: throw D.Refused(D.Stop.PAIR)
        val execution = currentCoroutineContext()
        try {
            Qwen4Model.files.verify(pair) { execution.ensureActive() }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw D.Refused(D.Stop.PAIR) }
        val root = File(context.noBackupFilesDir, D.ASSET_DIR)
        Files.createDirectories(root.toPath())
        checkD(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS), D.Stop.PAYLOAD)
        // A prior app crash may leave a directory and/or incumbent child. Do not touch either.
        checkD(root.list()?.all { it == reportName } == true && portClosed(), D.Stop.ENDPOINT)
        val directory = Files.createTempDirectory(root.toPath(), "attempt-").toFile()
        val id = UUID.randomUUID().toString()
        try {
            val libs = File(directory, "bmoe-libs")
            checkD(libs.mkdir(), D.Stop.PAYLOAD)
            // Never modify/use the production mutable symlink/search directory.
            val bmoeLibraries = nativeDir.listFiles()?.filter { it.name != D.HOST_NAME && isBmoeLibraryName(it.name) && it.isFile }
                ?: throw D.Refused(D.Stop.PAYLOAD)
            checkD(bmoeLibraries.any { it.name == "libc++_shared.so" } && bmoeLibraries.any { it.name == "libbmoe-ggml-base.so" }, D.Stop.PAYLOAD)
            bmoeLibraries.forEach { Os.symlink(it.absolutePath, File(libs, it.name).absolutePath) }
            val host = File(nativeDir, D.HOST_NAME)
            checkD(isArm64Elf(host) && sha256(host) == D.HOST_SHA, D.Stop.PAYLOAD)
            fun persist(result: D.Result): String {
                val text = render(id, result)
                // Only one bounded, sanitized report. Never save a process log, request body, key or file path.
                val staged = File(directory, "report.txt")
                staged.writeText(text)
                Files.move(staged.toPath(), File(root, reportName).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                return text
            }
            var attempt: Attempt? = null
            var rechecked = false
            var admitted: D.Host? = null
            val result = try {
                D.probe(object : D.Run {
                    override fun host() = reading()
                    override suspend fun start(): D.Session {
                        val dsp = File(directory, "dsp-v81")
                        prepareDsp(dsp)
                        val key = "q4-diag-${UUID.randomUUID()}"
                        val keyFile = File(directory, "key")
                        Files.createFile(keyFile.toPath())
                        Os.chmod(keyFile.absolutePath, 0x180) // 0600
                        keyFile.writeText(key)
                        val args = D.args(server.absolutePath, pair.first.absolutePath, directory.absolutePath,
                            checkNotNull(pair.first.parentFile).absolutePath, keyFile.absolutePath, appPid)
                        val environment = D.environment(libs.absolutePath, host.absolutePath, dsp.absolutePath)
                        val samples = D.Samples()
                        val job = currentCoroutineContext()
                        val startTime = SystemClock.elapsedRealtime()
                        val child = try {
                            owner.startChild(prepare = {
                                checkD(Qwen4Model.files.ready(pairRoot) == pair, D.Stop.PAIR)
                                checkD(portClosed(), D.Stop.ENDPOINT)
                                val start = reading()
                                rechecked = true
                                admitted = start
                                checkD(start != null && D.safeStart(start), D.Stop.RESOURCE_BASELINE)
                                samples.take(D.Phase.START, D.Memory(checkNotNull(start).availableKiB, null, null, null, null, null, null))
                                ProcessBuilder(args).apply {
                                    environment().apply { clear(); putAll(environment) }
                                    directory(directory)
                                    redirectErrorStream(true)
                                }.also { job.ensureActive() }
                            }, spawn = { it.start() })
                        } catch (e: CancellationException) { throw e }
                        catch (e: D.Refused) { throw e }
                        catch (_: Exception) { throw D.Refused(D.Stop.START) }
                        return Attempt(child, startTime, key, pair, args, File(dsp, D.DSP_NAME).absolutePath, samples)
                            .also { attempt = it }
                    }
                })
            } catch (e: CancellationException) {
                // D.probe has already attempted non-cancellable cleanup; retain only bounded evidence.
                val observation = attempt?.observation()
                val stop = if (runCatching { owner.requireNoChild() }.isFailure || attempt?.exited == false)
                    D.Stop.EXIT_UNCONFIRMED else D.Stop.CANCELLED
                runCatching { persist(D.Result(stop, observation, admitted)) }
                throw e
            }
            return persist(if (rechecked) result.copy(host = admitted) else result)
        } finally {
            // A failed spawn or uncertain exit retains owner state and the attempted directory.
            // Never delete an uncertain running child's resources, launch again, or release a false success.
            if (runCatching { owner.requireNoChild() }.isSuccess) directory.deleteRecursively()
        }
    }

    private fun prepareDsp(dir: File) {
        checkD(dir.mkdir(), D.Stop.PAYLOAD)
        Os.chmod(dir.absolutePath, 0x1c0) // 0700
        val physical = File(dir, D.DSP_NAME)
        context.assets.open("${D.ASSET_DIR}/${D.DSP_NAME}").use { input ->
            physical.outputStream().use { out -> input.copyTo(out) }
        }
        Os.chmod(physical.absolutePath, 0x100) // readonly 0400
        checkD(physical.length() == 1002376L && sha256(physical) == D.DSP_SHA, D.Stop.PAYLOAD)
    }

    private inner class Attempt(
        private val child: Process, private val startMs: Long,
        private val key: String, private val pair: VerifiedModelPair.Identity,
        private val args: List<String>, private val dspPath: String, private val samples: D.Samples,
    ) : D.Session {
        private var id: D.Child? = null
        private val posted = D.Submission()
        private val log = BoundedLog(child.inputStream)
        private var lastSample = 0L
        private var usage: D.Usage? = null
        private var cache: Int? = null
        private var cycles: Long? = null
        private var requestFrom: Long? = null
        private var requestDeadline = 0L
        private var probeCompleted = false
        var exited: Boolean? = null; private set

        fun observation(reason: D.Stop? = null) =
            D.Observation(id, usage, cache, cycles, samples.snapshot(), reason, probeCompleted)

        override suspend fun once(): D.Observation {
            var reason: D.Stop? = null
            try {
                val actual = discoverChild(child, args) ?: throw D.Refused(D.Stop.READY_IDENTITY)
                id = actual
                val startDeadline = startMs + D.START_MS
                do {
                    tick(D.Phase.LOADING, force = true)
                    checkD(SystemClock.elapsedRealtime() < startDeadline, D.Stop.START)
                    val ready = monitor(D.Phase.LOADING, startDeadline, D.Stop.START) {
                        try { call("/api/info", key, null, 1500) } catch (_: IOException) { null }
                    }
                    val state = ready?.value("state")
                    if (state == "error") throw D.Refused(D.Stop.START)
                    if (state == "ready") {
                        val model = ready?.get("model") as? JsonObject
                        checkD(model?.value("path") == pair.first.absolutePath && model?.value("arch") == "qwen4exp", D.Stop.READY_IDENTITY)
                        break
                    }
                    delay(D.SAMPLE_MS)
                } while (true)
                // Drain startup activity before opening the sole request window.
                var quiet = log.sequence
                var settled = false
                repeat(8) {
                    if (!settled) {
                        checkD(SystemClock.elapsedRealtime() < startDeadline, D.Stop.START)
                        delay(D.SAMPLE_MS)
                        tick(D.Phase.READY, force = true)
                        settled = log.sequence == quiet && log.atLineBoundary
                        quiet = log.sequence
                    }
                }
                checkD(SystemClock.elapsedRealtime() < startDeadline, D.Stop.START)
                val startup = log.lines(actual)
                cache = D.effectiveCache(startup, actual)
                checkD(cache == D.CACHE_MIB, D.Stop.EFFECTIVE_CACHE)
                checkD(settled && startup.any { listening.matches(it.text) } &&
                    D.readyV81(startup, actual, dspPath), D.Stop.READY_IDENTITY)
                checkD(Qwen4Model.files.ready(pairRoot) == pair, D.Stop.PAIR)
                currentCoroutineContext().ensureActive()
                checkD(posted.claim(), D.Stop.PROBE)
                requestFrom = log.sequence
                requestDeadline = SystemClock.elapsedRealtime() + D.REQUEST_MS
                val value = monitor(D.Phase.GENERATION, requestDeadline, D.Stop.PROBE) {
                    try { call("/v1/chat/completions", key, probeBody(), D.REQUEST_MS) } catch (_: IOException) { null }
                }
                usage = value?.let(::parseUsage)
                tick(D.Phase.GENERATION, force = true)
                checkD(value != null && usage != null, D.Stop.PROBE)
                // Drain native completion writes, not another HTTP request.
                delay(D.SAMPLE_MS)
                tick(D.Phase.GENERATION, force = true)
                checkD(SystemClock.elapsedRealtime() < requestDeadline && log.atLineBoundary, D.Stop.PROBE)
                checkD(Qwen4Model.files.ready(pairRoot) == pair, D.Stop.PAIR)
                probeCompleted = D.completedProbe(log.lines(actual), D.Step(actual, checkNotNull(requestFrom), log.sequence), checkNotNull(usage))
                checkD(probeCompleted, D.Stop.PROBE)
            } catch (e: D.Refused) { reason = e.reason }
            return observation(reason)
        }

        private suspend fun <T> monitor(phase: D.Phase, deadline: Long, onTimeout: D.Stop, action: suspend () -> T): T = coroutineScope {
            val io = async { action() }
            while (!io.isCompleted) {
                checkD(SystemClock.elapsedRealtime() < deadline, onTimeout)
                tick(phase)
                delay(75)
            }
            checkD(SystemClock.elapsedRealtime() < deadline, onTimeout)
            io.await()
        }

        private fun tick(phase: D.Phase, force: Boolean = false) {
            val now = SystemClock.elapsedRealtime()
            val actual = id ?: throw D.Refused(D.Stop.READY_IDENTITY)
            checkD(child.isAlive && childIdentity(actual.pid, args) == actual, D.Stop.READY_IDENTITY)
            // The pipe belongs to the tracked Process. Preserve evidence before testing later safety failures.
            try { log.pump() } catch (_: IOException) { throw D.Refused(D.Stop.RESOURCE_SAMPLE) }
            finally {
                requestFrom?.let { start ->
                    if (SystemClock.elapsedRealtime() < requestDeadline) {
                        val seen = D.projectionCycles(log.lines(actual), D.Step(actual, start, log.sequence))
                        if (seen != null) cycles = maxOf(cycles ?: seen, seen)
                    }
                }
            }
            checkD(!log.dspFailed, D.Stop.DSP_FAILURE)
            if (!force && now - lastSample < D.SAMPLE_MS) return
            lastSample = now
            val current = reading()
            samples.take(phase, readSample(current, actual.pid))
            checkD(current != null && D.safeRunning(current), D.Stop.RESOURCE_SAMPLE)
        }

        override suspend fun stopAndConfirm(): Boolean {
            owner.stopChild { p ->
                runCatching { p.destroy() }
                if (runCatching { p.waitFor(3, TimeUnit.SECONDS) }.getOrDefault(false).not()) {
                    runCatching { p.destroyForcibly() }
                    runCatching { p.waitFor(3, TimeUnit.SECONDS) }
                }
            }
            val current = reading()
            samples.take(D.Phase.EXIT, readSample(current, null))
            val confirmed = runCatching { owner.requireNoChild(); child.exitValue(); portClosed() }.getOrDefault(false)
            exited = confirmed
            if (confirmed) runCatching { child.inputStream.close(); child.errorStream.close(); child.outputStream.close() }
            return confirmed
        }

        override fun finalObservation(observation: D.Observation) = observation.copy(memory = samples.snapshot())
    }

    private fun portClosed(): Boolean = try {
        Socket(Proxy.NO_PROXY).use { it.connect(InetSocketAddress("127.0.0.1", BmoePlanner.PORT), 250) }
        false
    } catch (_: ConnectException) { true }
    catch (_: Exception) { false }

    private fun reading(): D.Host? = runCatching {
        val available = procValue(File("/proc/meminfo"), "MemAvailable") ?: return null
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        if (mem.threshold <= 0L || mem.threshold >= mem.totalMem) return null
        val thermal = power.currentThermalStatus
        if (thermal !in PowerManager.THERMAL_STATUS_NONE..PowerManager.THERMAL_STATUS_SHUTDOWN) return null
        D.Host(available, D.reserveMiB(mem.threshold), mem.lowMemory, thermal >= PowerManager.THERMAL_STATUS_SEVERE)
    }.getOrNull()

    // Android has no public Process.pid(). Match the managed live handle to exactly one
    // same-parent, same-UID process with the pinned executable and this attempt’s unique argv.
    // If procfs disallows any necessary observation, identity is unproved and submission stops.
    private fun discoverChild(child: Process, args: List<String>): D.Child? {
        if (!child.isAlive) return null
        val candidates = File("/proc").list() ?: return null
        return candidates.asSequence().mapNotNull(String::toLongOrNull)
            .mapNotNull { childIdentity(it, args) }.take(2).toList().singleOrNull()?.takeIf { child.isAlive }
    }

    private fun childIdentity(pid: Long, args: List<String>): D.Child? = runCatching {
        val proc = File("/proc/$pid")
        val stat = File(proc, "stat").readText().substringAfterLast(") ").trim().split(' ')
        if (stat[0] in setOf("Z", "X") || stat[1].toInt() != appPid || Os.readlink(File(proc, "exe").path) != server.absolutePath) return null
        val uid = File(proc, "status").useLines { seq ->
            seq.firstOrNull { it.startsWith("Uid:") }?.substringAfter(':')?.trim()?.split(Regex("\\s+"))
        } ?: return null
        if (uid.size != 4 || uid.any { it.toIntOrNull() != AndroidProcess.myUid() }) return null
        // The key *path* contains a unique private attempt directory, never the secret.
        val argv = File(proc, "cmdline").inputStream().buffered().use { input ->
            val bytes = ByteArray(8192)
            var used = 0
            while (used < bytes.size) {
                val count = input.read(bytes, used, bytes.size - used)
                if (count <= 0) break
                used += count
            }
            if (used == 0 || used == bytes.size || bytes[used - 1] != 0.toByte()) return null
            bytes.decodeToString(0, used - 1, throwOnInvalidSequence = true).split(Char(0))
        }
        if (argv != args) return null
        D.Child(pid, stat[19].toLong())
    }.getOrNull()

    private fun readSample(reading: D.Host?, child: Long?): D.Memory {
        val status = child?.let { File("/proc/$it/status") }
        return D.Memory(reading?.availableKiB, status?.let { procValue(it, "VmHWM") }, status?.let { procValue(it, "VmRSS") },
            procValue(File("/proc/self/smaps_rollup"), "Pss"), child?.let { procValue(File("/proc/$it/smaps_rollup"), "Pss") },
            null, null) // No audited, disjoint FastRPC/DSP usage interfaces in the App UID yet.
    }

    private fun procValue(file: File, key: String): Long? = runCatching {
        val value = file.useLines { seq -> seq.firstOrNull { it.startsWith("$key:") } }
        val pieces = value?.substringAfter(':')?.trim()?.split(Regex("\\s+"))
        if (pieces?.size == 2 && pieces[1] == "kB") pieces[0].toLongOrNull()?.takeIf { it >= 0 } else null
    }.getOrNull()

    private fun probeBody(): RequestBody {
        val spec = buildJsonObject {
            put("model", Qwen4Model.firstName)
            putJsonArray("messages") { add(buildJsonObject { put("role", "user"); put("content", D.PROBE) }) }
            put("temperature", 0); put("seed", D.SEED); put("max_tokens", D.TOKENS); put("stream", false)
        }.toString().toByteArray(Charsets.UTF_8)
        return object : RequestBody() {
            private val written = AtomicBoolean()
            override fun contentType() = jsonType
            override fun contentLength() = spec.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                if (!written.compareAndSet(false, true)) throw IOException("Diagnostic body already sent")
                sink.write(spec)
            }
        }
    }

    private suspend fun call(path: String, key: String, body: RequestBody?, timeoutMs: Long): JsonObject? = suspendCancellableCoroutine { c ->
        check((body == null && path == "/api/info") || (body != null && path == "/v1/chat/completions"))
        val request = Request.Builder().url(loopback + path).header("Authorization", "Bearer $key")
            .header("Connection", "close").apply { if (body == null) get() else post(body) }.build()
        val call = client.newCall(request)
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        c.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { c.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                val value = response.use { resp ->
                    if (!resp.isSuccessful || !c.isActive) return@use null
                    runCatching {
                        val source = resp.body?.source() ?: return@use null
                        if (source.request(65_537)) return@use null
                        Json.parseToJsonElement(source.readUtf8()) as? JsonObject
                    }.getOrNull()
                }
                c.resume(value)
            }
        })
    }

    private fun parseUsage(response: JsonObject): D.Usage? = runCatching {
        val usage = response["usage"] as? JsonObject ?: return null
        val choices = response["choices"] as? JsonArray ?: return null
        val choice = choices.singleOrNull() as? JsonObject ?: return null
        val prompt = (usage["prompt_tokens"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null
        val generated = (usage["completion_tokens"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null
        D.Usage(prompt, generated, choice.value("finish_reason")?.takeIf { it == "length" || it == "stop" })
    }.getOrNull()

    private fun JsonObject.value(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull

    private fun render(id: String, result: D.Result) = buildString {
        appendLine("单次 Qwen4 HTP0 诊断 $id · ${result.stop}")
        appendLine("固定 2048 ctx / ubatch 16 / 行流 64 MiB / 专家缓存 ${D.CACHE_MIB} MiB / seed ${D.SEED} / greedy / 上限 ${D.TOKENS} tokens")
        appendLine("双片修订 ${Qwen4Model.REVISION}；已再验整 SHA。页缓存未清；不代表生产 NPU 就绪。")
        val host = result.host
        appendLine(if (host == null) "启动主机指标：未知；最低启动门槛 ${D.startupFloorMiB(1024)} MiB。" else
            "启动主机指标：MemAvailable=${host.availableKiB} KiB，低内存=${host.low}，严重热=${host.severe}；启动门槛 ${D.startupFloorMiB(host.reserveMiB)} MiB，运行保留 ${host.reserveMiB} MiB。")
        val observed = result.observation
        appendLine("HTP0 output.weight MUL_MAT：${observed?.cycles?.let { "已观测（采样最大 $it cycles）" } ?: "未证实"}。")
        appendLine("探针：${if (observed?.probeCompleted == true) "正常结束" else "未证实正常结束"}；结束状态 ${result.stop}。")
        if (observed != null) {
            appendLine("PID/startTicks=${observed.child?.pid ?: "未知"}/${observed.child?.startTicks ?: "未知"}；有效缓存=${observed.cacheMiB ?: "未知"} MiB；tokens=${observed.usage?.let { "${it.prompt}/${it.completion}" } ?: "未知"}；HTTP finish=${observed.usage?.finish ?: "未知"}。")
            appendLine("采样目标 ${D.SAMPLE_MS} ms（按阶段可加采）；下列系统内存取最小值，其他取采样最大值而非绝对峰值，单位 KiB。")
            appendLine("字段顺序：MemAvailable、VmHWM、RSS、App PSS、子进程 PSS、FastRPC、DSP；括号内为未知样本数量，不相加。")
            observed.memory.forEach { p -> appendLine("${p.phase} n=${p.samples}: " + p.extreme.mapIndexed { i, n -> "${n ?: "未知"}(${p.unknown[i]})" }.joinToString(" ")) }
        }
    }

    private class BoundedLog(private val input: java.io.InputStream) {
        private val pending = ByteArrayOutputStream()
        private val retained = mutableListOf<Pair<Long, String>>()
        private val buffer = ByteArray(8192)
        private var total = 0
        var sequence = 0L; private set
        var dspFailed = false; private set
        val atLineBoundary get() = pending.size() == 0 && input.available() == 0
        fun lines(child: D.Child) = retained.map { (n, s) -> D.Profile(child, n, s) }
        fun pump() {
            repeat(32) {
                val available = input.available()
                if (available <= 0) return
                val length = input.read(buffer, 0, minOf(available, buffer.size))
                if (length <= 0) return
                total += length
                checkD(total <= 4 * 1024 * 1024, D.Stop.RESOURCE_SAMPLE)
                for (i in 0 until length) {
                    val b = buffer[i].toInt() and 0xff
                    if (b == 10) {
                        sequence++
                        val line = pending.toString(Charsets.UTF_8.name()).trimEnd('\r')
                        pending.reset()
                        val failure = D.dspFailure(line)
                        if (failure || listOf("ggml-hex: HTP0 profile-op MUL_MAT|output.weight ", "ggml-hex: HTP0 new session :",
                                "bmoe: answer: ", "bmoe: expert streaming ON", "bmoe-server ").any(line::startsWith)) {
                            checkD(retained.size < 1024, D.Stop.RESOURCE_SAMPLE)
                            retained += sequence to line
                        }
                        if (failure) {
                            dspFailed = true
                            return
                        }
                    } else {
                        checkD(pending.size() < 8192, D.Stop.RESOURCE_SAMPLE)
                        pending.write(b)
                    }
                }
            }
        }
    }

    companion object {
        private val listening = Regex("""bmoe-server [^ ]+ listening on (?:http://)?127\.0\.0\.1:${BmoePlanner.PORT}/?""")
        private fun checkD(well: Boolean, failure: D.Stop) { if (!well) throw D.Refused(failure) }
    }
}
