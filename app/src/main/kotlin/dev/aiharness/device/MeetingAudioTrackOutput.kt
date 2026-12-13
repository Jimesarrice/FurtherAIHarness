package dev.aiharness.device

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper

/** The static track contains only the attested PCM interval; there is nothing after its final frame. */
internal class MeetingAudioTrackOutput(
    context: Context,
    samples: ShortArray,
    private val positionChanged: () -> Unit,
) : MeetingPlaybackOutput {
    private val audio = checkNotNull(context.getSystemService(AudioManager::class.java))
    private val pollLock = Any()
    private var polling = false
    private val handler = Handler(Looper.getMainLooper())
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private var request: AudioFocusRequest? = null
    private val track = AudioTrack.Builder()
        .setAudioAttributes(attrs)
        .setAudioFormat(AudioFormat.Builder().setSampleRate(16_000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size * 2).build()
    private val poll = object : Runnable {
        override fun run() {
            val active = synchronized(pollLock) {
                if (polling) handler.postDelayed(this, 100)
                polling
            }
            if (active) positionChanged()
        }
    }

    init {
        try {
            check(track.write(samples, 0, samples.size) == samples.size)
            track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
                override fun onMarkerReached(track: AudioTrack) = positionChanged()
                override fun onPeriodicNotification(track: AudioTrack) = Unit
            }, handler)
            check(track.setNotificationMarkerPosition(samples.size) == AudioTrack.SUCCESS)
        } catch (e: Exception) {
            track.release()
            throw e
        }
    }

    override val frame: Int get() = track.playbackHeadPosition

    override fun start(onFocusLost: () -> Unit): Boolean {
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
                ) onFocusLost()
            }, handler).build()
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        request = focus
        track.play()
        synchronized(pollLock) {
            polling = true
            handler.post(poll)
        }
        return true
    }

    override fun pause() {
        try { track.pause() } finally { abandonFocus() }
    }

    override fun seek(frame: Int) {
        check(track.setPlaybackHeadPosition(frame) == AudioTrack.SUCCESS)
    }

    private fun abandonFocus() {
        synchronized(pollLock) {
            polling = false
            handler.removeCallbacks(poll)
        }
        val previous = request
        request = null
        previous?.let(audio::abandonAudioFocusRequest)
    }

    override fun close() {
        try { abandonFocus() } finally { track.release() }
    }
}
