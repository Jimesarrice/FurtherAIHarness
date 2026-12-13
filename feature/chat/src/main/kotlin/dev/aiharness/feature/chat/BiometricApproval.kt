package dev.aiharness.feature.chat

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Callbacks and disposal run on the main thread. A dismissed challenge can never be reused. */
internal class BiometricChallenge(private val reply: (Boolean) -> Unit) {
    private var pending = true

    fun finish(verified: Boolean) {
        if (!pending) return
        pending = false
        reply(verified)
    }
}

@Composable
fun BiometricApprovalEffect(prompt: ApprovalPrompt, onResult: (Boolean) -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(prompt, context, view, lifecycle) {
        val challenge = BiometricChallenge(onResult)
        val signal = CancellationSignal()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) {
                challenge.finish(false)
                signal.cancel()
            }
        }
        lifecycle.addObserver(observer)
        // Prior APIs cannot request the explicit strong-only policy used here.
        if (Build.VERSION.SDK_INT < 30 || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            challenge.finish(false)
        } else {
            try {
                requestStrongBiometric(context, view, prompt, signal, challenge)
            } catch (_: Exception) {
                challenge.finish(false)
            }
        }
        onDispose {
            lifecycle.removeObserver(observer)
            challenge.finish(false)
            signal.cancel()
        }
    }
}

@RequiresApi(30)
private fun requestStrongBiometric(context: Context, view: View, prompt: ApprovalPrompt, signal: CancellationSignal, challenge: BiometricChallenge) {
    val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG
    if (context.getSystemService(BiometricManager::class.java)?.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
        challenge.finish(false)
        return
    }
    val executor = context.mainExecutor
    val biometricPrompt = BiometricPrompt.Builder(context)
        .setTitle("验证高风险工具操作")
        .setSubtitle(prompt.toolName)
        .setDescription(prompt.argumentsJson.take(400))
        .setAllowedAuthenticators(authenticators)
        .setNegativeButton("取消", executor) { _, _ -> challenge.finish(false) }
        .build()
    dev.aiharness.core.ui.components.performLightHaptic(view)
    biometricPrompt.authenticate(signal, executor, object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            challenge.finish(result.authenticationType == BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC)
        }

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            challenge.finish(false)
        }
    })
}
