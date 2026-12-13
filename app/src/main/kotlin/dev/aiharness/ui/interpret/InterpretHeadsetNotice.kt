package dev.aiharness.ui.interpret

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.ui.R
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow

@Composable
internal fun InterpretHeadsetNotice() {
    val context = LocalContext.current.applicationContext
    val outputs = remember(context) { headsetAvailable(context.getSystemService(AudioManager::class.java)) }
    val available by outputs.collectAsStateWithLifecycle(initialValue = null)
    if (available == false) {
        Text(stringResource(R.string.interpret_headset_disconnected), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun headsetAvailable(audio: AudioManager?) = callbackFlow<Boolean?> {
    if (audio == null) { close(); return@callbackFlow }
    fun refresh() {
        // Read all outputs again: removing one device does not imply the last headset is gone.
        val available = try {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                when (device.type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_HEARING_AID -> true
                    else -> false
                }
            }
        } catch (_: RuntimeException) { null } // Unknown is not evidence that no headphones are connected.
        trySend(available)
    }
    val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refresh()
    }
    try {
        audio.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
    } catch (_: RuntimeException) { close(); return@callbackFlow }
    refresh()
    awaitClose { audio.unregisterAudioDeviceCallback(callback) }
}
