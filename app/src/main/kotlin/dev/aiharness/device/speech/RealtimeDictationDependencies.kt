package dev.aiharness.device.speech

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.device.MeetingRecorder
import dev.aiharness.device.RealtimeDictationWebSocketTransport
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@Singleton
internal class RealtimeDictationRuntime @Inject constructor(
    @ApplicationContext context: Context,
    settings: SettingsStore,
    vault: SecretVault,
    recorder: MeetingRecorder,
) {
    private val meter = DictationLevelMeter()
    private val transport by lazy { RealtimeDictationWebSocketTransport.createLive() }
    val level = meter.level
    val source = ForegroundRealtimeDictation(
        settings, vault::get, AndroidQwen3AsrPcmPlatform(context, minBufferSamples = 3_200, meter = meter),
        recorder::withIdleMicrophone,
        { recipient, bearer -> transport.startLive(recipient, bearer) }, SystemClock::elapsedRealtime,
        { context.getSystemService(AudioManager::class.java)?.mode != AudioManager.MODE_NORMAL },
    ).also { owner ->
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            settings.realtimeDictation.collect(owner::settingsChanged)
        }
    }
}

@HiltViewModel
internal class RealtimeDictationDependencies @Inject constructor(runtime: RealtimeDictationRuntime) : ViewModel() {
    val source = runtime.source
    val level = runtime.level
}
