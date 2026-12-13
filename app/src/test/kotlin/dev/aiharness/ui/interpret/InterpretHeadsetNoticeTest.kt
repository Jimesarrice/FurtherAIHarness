package dev.aiharness.ui.interpret

import android.app.Application
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.ui.createRobolectricComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioManager

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "zh-rCN")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InterpretHeadsetNoticeTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private lateinit var audio: ShadowAudioManager
    private val notice get() = compose.onNodeWithText("未连接耳机，只显示字幕")

    @Test fun `speaker and input-only headset do not hide the notice`() {
        showNotice(output(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER), output(AudioDeviceInfo.TYPE_BLE_SPEAKER))
        notice.assertIsDisplayed()
    }

    @Test fun `notice tracks connection of wired USB and Bluetooth outputs and removal of the last headset`() {
        val bluetooth = output(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        val usb = output(AudioDeviceInfo.TYPE_USB_HEADSET)
        val wired = output(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        showNotice(output(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER), bluetooth)
        notice.assertDoesNotExist()

        compose.runOnIdle { audio.addOutputDevice(usb, true); audio.removeOutputDevice(bluetooth, true) }
        notice.assertDoesNotExist()
        compose.runOnIdle { audio.removeOutputDevice(usb, true) }
        notice.assertIsDisplayed()
        compose.runOnIdle { audio.addOutputDevice(wired, true) }
        notice.assertDoesNotExist()
        compose.runOnIdle { audio.removeOutputDevice(wired, true) }
        notice.assertIsDisplayed()
    }

    private fun showNotice(vararg outputs: AudioDeviceInfo) {
        val context = ApplicationProvider.getApplicationContext<Application>()
        audio = shadowOf(checkNotNull(context.getSystemService(AudioManager::class.java)))
        audio.setOutputDevices(outputs.toList())
        audio.setInputDevices(listOf(output(AudioDeviceInfo.TYPE_WIRED_HEADSET)))
        compose.setContent { MaterialTheme { InterpretHeadsetNotice() } }
    }

    private fun output(type: Int) = AudioDeviceInfoBuilder.newBuilder().setType(type).build()
}
