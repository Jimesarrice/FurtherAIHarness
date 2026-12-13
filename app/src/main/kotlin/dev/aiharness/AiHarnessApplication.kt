package dev.aiharness

import android.app.Application
import android.util.Log
import dagger.hilt.android.HiltAndroidApp
import dev.aiharness.device.DownloadManifests
import dev.aiharness.feature.providers.DeepSeekAutoSync
import dev.aiharness.shortcut.AppShortcuts
import dev.aiharness.widget.TodoWidgetUpdates
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Hilt 依赖图的根。
 *
 * 启动时同步读一次小型内置下载清单，不发起下载；引擎和模型仍留到实际使用时加载。
 */
@HiltAndroidApp
class AiHarnessApplication : Application() {

    @Inject lateinit var assistantSeeder: AssistantSeeder
    @Inject lateinit var deepSeekAutoSync: DeepSeekAutoSync
    @Inject lateinit var todoReminders: dev.aiharness.device.TodoReminderCoordinator
    @Inject lateinit var todoWidgetUpdates: TodoWidgetUpdates
    @Inject lateinit var speechAssets: dev.aiharness.device.SpeechAssets

    @Inject lateinit var automation: dev.aiharness.automation.AutomationRuntime

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val foregroundSyncStarted = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        if (android.os.Build.VERSION.SDK_INT >= 28 &&
            getProcessName() == packageName + dev.aiharness.device.MobiInferService.PROCESS_SUFFIX) return
        DownloadManifests.initialize { assets.open("download-manifest.json").bufferedReader(Charsets.UTF_8) }
            .onFailure { Log.e("AIH-DOWNLOAD", "Bundled download manifest rejected; downloads disabled", it) }
        val memory=android.app.ActivityManager.MemoryInfo()
        getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(memory)
        val advertised=if(android.os.Build.VERSION.SDK_INT>=34) memory.advertisedMem else memory.totalMem
        val visibleGb=(advertised.takeIf{it>0}?:memory.totalMem).toDouble()/(1024.0*1024*1024)
        val ramGb=listOf(2,3,4,6,8,12,16,18,24,32,48,64).minBy{ kotlin.math.abs(it-visibleGb) }
        dev.aiharness.core.engine.LocalInferenceGuard.configure(ramGb)
        todoReminders.start()
        automation.start()
        todoWidgetUpdates.start()
        AppShortcuts.install(this)
        appScope.launch { runCatching { assistantSeeder.seed() } }
        // Hash installed speech models in the background so recordings reuse the verified result.
        appScope.launch { kotlinx.coroutines.delay(3_000); runCatching { speechAssets.warmUpHashes() } }
        appScope.launch { runCatching { dev.aiharness.device.TrashMaintenance.schedule(this@AiHarnessApplication);dev.aiharness.device.TrashMaintenance.cleanup(this@AiHarnessApplication) } }
    }

    internal fun syncProvidersOnFirstForeground() {
        // A widget or reminder broadcast can cold-start this process without opening the app.
        if (!foregroundSyncStarted.compareAndSet(false, true)) return
        appScope.launch { runCatching { deepSeekAutoSync.run() } }
    }
}