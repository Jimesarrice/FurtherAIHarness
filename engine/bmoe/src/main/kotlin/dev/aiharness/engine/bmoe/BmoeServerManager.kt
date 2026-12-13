package dev.aiharness.engine.bmoe

import android.content.Context
import android.os.Build
import android.os.Process as AndroidProcess
import android.system.Os
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * bmoe-server 进程的生命周期。
 *
 * 二进制以 libbmoe-server.so 命名随 APK 分发：Android 只允许执行 nativeLibraryDir 下的
 * lib*.so，官方 Android App 也采用同一方式（ProcessBuilder，无 JNI）。
 * 本地聊天与局域网服务共用同一个进程；局域网模式仅把监听地址改成 0.0.0.0 并要求 API Key。
 */
@Singleton
class BmoeServerManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ownership = BmoeProcessOwnership()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val client = OkHttpClient.Builder()
        .proxy(java.net.Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(BmoeServerState())
    val state: StateFlow<BmoeServerState> = _state.asStateFlow()

    private var activeModel: BmoeLaunch? = null
    private var activeShare = false
    private var idleJob: Job? = null

    /**
     * BMOE 的核心库以 `libbmoe-*.so` 私有前缀随 APK 分发，后端模块只保留
     * `libggml-cpu-android_*`，与 :engine:local 的同名库隔离。
     */
    private val nativeDir: File get() = File(context.applicationInfo.nativeLibraryDir)
    val serverBinary: File get() = File(nativeDir, SERVER_BINARY)

    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= 29 && serverBinary.isFile

    val isQwen4Supported: Boolean by lazy { qwen4RuntimeError(context) == null }

    /** 已保存的局域网 API Key；首次调用生成。 */
    fun apiKey(): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_API, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = "bmoe-" + UUID.randomUUID().toString().replace("-", "").take(20)
        prefs.edit().putString(KEY_API, generated).apply()
        return generated
    }

    fun lanIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    /**
     * 确保指定模型的 bmoe-server 已加载并就绪。
     * 同一模型且已就绪时直接复用；请求局域网时会把仅回环的实例升级重启。
     */
    suspend fun ensureStarted(model: File, share: Boolean): String {
        ensureSession(model, share, expectedProfile = null)
        return BmoePlanner.apiBaseUrl()
    }

    /** Capture the READY child and its credential together under the model-selection lock. */
    internal suspend fun ensureSession(
        model: File,
        share: Boolean,
        expectedProfile: BmoeProfile?,
        requirePrivate: Boolean = false,
    ): BmoeReadySession = ownership.withLifecycle {
        check(!requirePrivate || (!share && !activeShare)) { "请先关闭 BigMoeOnEdge 局域网共享，再使用工作区工具。" }
        val launch = BmoePlanner.resolveLaunch(File(context.filesDir, Qwen4Model.ROOT_DIRECTORY), model, share)
        require(expectedProfile == null || launch.profile == expectedProfile) { "模型身份与请求的流式配置不匹配。" }
        check(isQwen4Supported) { "此 APK 缺少 Qwen4 CPU 运行时（arm64-v8a）。" }
        idleJob?.cancel()
        idleJob = null
        val session = ownership.ready
        if (session != null && session.child === ownership.current && session.child.isAlive &&
            _state.value.status == BmoeStatus.READY &&
            activeModel == launch &&
            (activeShare || !share)
        ) {
            Log.i(TAG, "reuse server model=${model.name} share=$activeShare")
            return@withLifecycle session
        }
        stopLocked("restart")
        ownership.requireNoChild() // Check before hashing the pair or replacing the key file.
        try {
            launch.pair?.let {
                val job = currentCoroutineContext()
                Qwen4Model.files.verify(it) { job.ensureActive() }
            }
            currentCoroutineContext().ensureActive()
            startLocked(launch, share)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Loading can be cancelled by leaving a chat; do not leave a child server behind.
            stopLocked("startup cancelled")
            throw e
        }
        checkNotNull(ownership.ready)
    }

    internal fun trySubmit(session: BmoeReadySession, cancel: () -> Unit): BmoeProcessOwnership.Submission? =
        ownership.trySubmit(session, cancel)

    suspend fun stop() = ownership.withLifecycle { stopLocked("requested") }

    /**
     * Non-waiting lease against this app-process singleton's child lifecycle. Does not stop
     * anything or attest to children launched outside this manager (including other same-UID
     * launchers or a prior app process). Close only after all deferred work and cleanup end.
     */
    fun tryReserveNoManagedProcess(): AutoCloseable? = ownership.tryReserveAbsence()

    /** 聊天引擎释放后延迟卸载，避免下一轮重新加载 60 秒。局域网共享时不自动停。 */
    fun scheduleIdleStop() {
        if (activeShare) return
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_UNLOAD_MS)
            ownership.withLifecycle { stopLocked("idle") }
        }
    }

    fun markError(message: String) {
        _state.update { it.copy(status = BmoeStatus.ERROR, message = message) }
    }

    suspend fun logTail(maxLines: Int = 24): String = runCatching {
        logFile().readLines().takeLast(maxLines).joinToString("\n")
    }.getOrDefault("")

    private suspend fun startLocked(launch: BmoeLaunch, share: Boolean) {
        val model = launch.first
        check(isSupported) { "APK 未包含 libbmoe-server.so（arm64-v8a）" }
        // A Qwen4 request racing a model switch must not authenticate to the replacement child.
        val key = "qwen4-${UUID.randomUUID()}"
        val keyFile = keyFile(key)
        val dataDir = File(context.filesDir, "bmoe-qwen4").apply { mkdirs() }
        val cacheMb = BmoePlanner.qwen4CacheMbFor(availableMemoryMb())
        val args = buildList {
            add(serverBinary.absolutePath)
            addAll(listOf("-m", model.absolutePath))
            addAll(BmoePlanner.profileArgs(launch.profile, cacheMb))
            addAll(listOf("--host", if (share) "0.0.0.0" else "127.0.0.1"))
            addAll(listOf("--port", BmoePlanner.PORT.toString()))
            addAll(listOf("--data-dir", dataDir.absolutePath))
            addAll(listOf("--models-dir", model.parentFile?.absolutePath.orEmpty()))
            add("--chat-only")
            addAll(listOf("--api-key-file", keyFile.absolutePath))
            addAll(listOf("--parent-pid", AndroidProcess.myPid().toString()))
        }

        _state.value = BmoeServerState(
            status = BmoeStatus.STARTING,
            modelName = model.name,
            port = BmoePlanner.PORT,
            shareOnNetwork = share,
            lanIp = lanIpv4(),
            message = "启动 BigMoeOnEdge（缓存 ${cacheMb} MiB）",
        )
        Log.i(TAG, "start model=${model.name} share=$share cacheMb=$cacheMb")

        val libDir = try {
            prepareLibraryDir()
        } catch (e: Exception) {
            val message = "bmoe-server 库目录准备失败：${e.message ?: e.javaClass.simpleName}"
            markError(message)
            throw IllegalStateException(message, e)
        }
        val job = currentCoroutineContext()
        val p = ownership.startChild(prepare = {
            check(dataDir.isDirectory && dataDir.canExecute()) { "BigMoeOnEdge 工作目录不可用。" }
            val output = logFile()
            // Verify deterministic redirect failures before entering ProcessBuilder.start().
            Files.newOutputStream(output.toPath(), StandardOpenOption.CREATE, StandardOpenOption.APPEND).use { }
            ProcessBuilder(args).apply {
                BmoePlanner.configureCpuEnvironment(environment(), libDir.absolutePath)
                directory(dataDir)
                redirectErrorStream(true)
                redirectOutput(ProcessBuilder.Redirect.appendTo(output))
            }.also { job.ensureActive() }
        }, spawn = { it.start() })
        activeModel = launch
        activeShare = share

        val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (!p.isAlive) {
                val tail = logTail()
                stopLocked("exited")
                _state.update {
                    it.copy(status = BmoeStatus.ERROR, message = "bmoe-server 退出：$tail")
                }
                error("bmoe-server 启动失败：$tail")
            }
            val info = queryInfo(key)
            when (info?.state) {
                "ready" -> {
                    currentCoroutineContext().ensureActive()
                    if (info.modelPath != model.absolutePath || info.architecture != "qwen4exp") {
                        val message = "Qwen4 就绪响应与所选分片或架构不匹配。"
                        stopLocked("wrong Qwen4 READY identity")
                        markError(message)
                        error(message)
                    }
                    _state.value = BmoeServerState(
                        status = BmoeStatus.READY,
                        modelName = info.modelName ?: model.name,
                        port = BmoePlanner.PORT,
                        shareOnNetwork = share,
                        lanIp = lanIpv4(),
                        loadElapsedSeconds = info.loadElapsedSeconds,
                        message = BmoePlanner.cpuReadyMessage(launch.profile, share),
                    )
                    ownership.publishReady(key, p)
                    Log.i(TAG, "ready model=${info.modelName} load=${info.loadElapsedSeconds}s")
                    return
                }
                "error" -> {
                    val tail = logTail()
                    stopLocked("error")
                    _state.update {
                        it.copy(status = BmoeStatus.ERROR, message = "加载失败：$tail")
                    }
                    error("bmoe-server 加载失败：$tail")
                }
                "loading", "planning" -> _state.update {
                    it.copy(
                        status = BmoeStatus.LOADING,
                        loadElapsedSeconds = info.loadElapsedSeconds,
                        message = "加载模型中（${info.loadElapsedSeconds.toInt()}s）",
                    )
                }
                else -> Unit
            }
            delay(1000)
        }
        stopLocked("timeout")
        _state.update { it.copy(status = BmoeStatus.ERROR, message = "加载超时（${START_TIMEOUT_MS / 1000}s）") }
        error("bmoe-server 加载超时")
    }

    /**
     * 仅将 bmoe 依赖加入搜索路径，避免 HyperOS 上工具链的 libjpeg.so 遮蔽系统版本。
     * 也不能把系统目录放在前面：system_ext 和 vendor 自带的 libc++_shared.so 会抢在 NDK 版本前加载。
     */
    private fun prepareLibraryDir(): File {
        val dir = File(context.noBackupFilesDir, "bmoe-lib")
        val path = Files.createDirectories(dir.toPath())
        Files.newDirectoryStream(path).use { entries ->
            entries.forEach { Files.delete(it) }
        }
        val libs = checkNotNull(nativeDir.listFiles()) { "无法读取应用原生库目录" }
        for (lib in libs) {
            if (isBmoeLibraryName(lib.name) && lib.isFile) {
                Os.symlink(lib.absolutePath, File(dir, lib.name).absolutePath)
            }
        }
        return dir
    }

    private suspend fun stopLocked(reason: String) {
        activeModel = null
        activeShare = false
        ownership.stopChild { p ->
            Log.i(TAG, "stop reason=$reason alive=${p.isAlive}")
            runCatching { p.destroy() }
            runCatching { if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly() }
        }
        _state.value = BmoeServerState(status = BmoeStatus.STOPPED, message = "")
    }

    private data class Info(
        val state: String,
        val modelName: String?,
        val modelPath: String?,
        val architecture: String?,
        val loadElapsedSeconds: Double,
    )

    private fun queryInfo(key: String): Info? = runCatching {
        val req = Request.Builder()
            .url("http://127.0.0.1:${BmoePlanner.PORT}/api/info")
            .header("Authorization", "Bearer $key")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val state = root["state"]?.jsonPrimitive?.contentOrNull ?: return@use null
            val model = root["model"] as? JsonObject
            val load = root["load_elapsed_s"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            Info(state, model?.get("name")?.jsonPrimitive?.contentOrNull,
                model?.get("path")?.jsonPrimitive?.contentOrNull,
                model?.get("arch")?.jsonPrimitive?.contentOrNull, load)
        }
    }.getOrNull()

    private fun availableMemoryMb(): Int = File("/proc/meminfo").useLines { lines ->
        lines.firstOrNull { it.startsWith("MemAvailable:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
            ?.div(1024)?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
            ?: error("无法读取 Qwen4 可用内存（MemAvailable）。")
    }

    private fun logFile(): File = File(context.filesDir, "bmoe/server.log").apply {
        parentFile?.mkdirs()
        if (length() > 4L * 1024 * 1024) delete()
    }

    private fun keyFile(key: String): File {
        val f = File(context.noBackupFilesDir, "bmoe-api-key")
        f.delete()
        f.createNewFile()
        Os.chmod(f.absolutePath, MODE_OWNER_RW)
        f.writeText(key)
        return f
    }

    companion object {
        /** Read-only check of what this process can launch from the installed APK. */
        fun qwen4RuntimeError(context: Context): String? = qwen4RuntimeError(
            sdk = Build.VERSION.SDK_INT,
            isArm64Process = { AndroidProcess.is64Bit() && isArm64Elf(File("/proc/self/exe")) },
            nativeLibraryDir = { context.applicationInfo.nativeLibraryDir },
        )

        private const val TAG = "AIH-BMOE"
        private const val PREFS = "bmoe_server"
        private const val KEY_API = "api_key"
        private const val START_TIMEOUT_MS = 240_000L
        private const val IDLE_UNLOAD_MS = 5 * 60_000L
        private const val MODE_OWNER_RW = 0x180 // 0600
    }
}

private const val SERVER_BINARY = "libbmoe-server.so"

internal fun qwen4RuntimeError(
    sdk: Int,
    isArm64Process: () -> Boolean,
    nativeLibraryDir: () -> String?,
    expectedSha256: String = Qwen4Model.SERVER_SHA256,
): String? {
    if (sdk < 29) return "Qwen4 需要 Android 10（API 29）或更高版本。"
    if (!isArm64Process()) return "无法确认当前应用进程为原生 arm64-v8a，不能导入 Qwen4。"
    // The APK extracts its native libraries; an entry inside a ZIP is not a launchable path.
    val dir = nativeLibraryDir()?.takeIf { it.isNotBlank() }?.let(::File)
    if (dir == null || !dir.isAbsolute || !dir.isDirectory || !dir.canRead() || !dir.canExecute()) {
        return "此 APK 的原生库目录不可用，不能导入 Qwen4。"
    }
    val server = File(dir, SERVER_BINARY)
    if (!server.isFile || !server.canRead() || !server.canExecute()) {
        return "此 APK 缺少可执行的 $SERVER_BINARY，不能导入 Qwen4。"
    }
    if (!isArm64Elf(server) || !runCatching { sha256(server) == expectedSha256 }.getOrDefault(false)) {
        return "此 APK 的 BMoE 服务不是受支持的 Qwen4 arm64 运行时。"
    }
    return null
}

internal fun isArm64Elf(file: File): Boolean = runCatching {
    java.io.DataInputStream(file.inputStream()).use { input ->
        val header = ByteArray(20).also(input::readFully)
        val elfType = header[16].toInt()
        header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
            header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte() &&
            header[4] == 2.toByte() && header[5] == 1.toByte() && header[6] == 1.toByte() &&
            (elfType == 2 || elfType == 3) && header[17] == 0.toByte() &&
            header[18] == 183.toByte() && header[19] == 0.toByte()
    }
}.getOrDefault(false)

internal fun isBmoeLibraryName(name: String): Boolean =
    name == "libc++_shared.so" ||
        (name.endsWith(".so") && (name.startsWith("libbmoe-") || name.startsWith("libggml-cpu-")))
