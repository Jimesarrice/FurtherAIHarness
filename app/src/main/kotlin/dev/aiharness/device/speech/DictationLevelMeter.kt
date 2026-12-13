package dev.aiharness.device.speech

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.sqrt

/** Only a normalized amplitude leaves capture; the borrowed PCM is neither retained nor copied. */
internal class DictationLevelMeter(private val nowMs: () -> Long = SystemClock::elapsedRealtime) {
    private val reading = MutableStateFlow(0f)
    val level = reading.asStateFlow()
    private var lastMs: Long? = null

    fun pcm(samples: ShortArray, offset: Int, count: Int) {
        if (count <= 0 || !due()) return
        var squares = 0L
        for (i in offset until offset + count) {
            val sample = samples[i].toLong()
            squares += sample * sample
        }
        reading.value = (sqrt(squares.toDouble() / count) / 32768.0 * 4).toFloat().coerceIn(0f, 1f)
    }

    // Android manages this microphone; some recognizers do not supply this optional callback.
    fun systemRms(db: Float) {
        if (db.isFinite() && due()) reading.value = ((db + 2f) / 12f).coerceIn(0f, 1f)
    }

    fun clear() { lastMs = null; reading.value = 0f }

    private fun due(): Boolean {
        val now = nowMs()
        if (lastMs?.let { now - it < 50 } == true) return false
        lastMs = now
        return true
    }
}
