package dev.aiharness.feature.chat

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.engine.ReadAloudCache
import dev.aiharness.core.engine.SpeechSynthesisService
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MessageTtsError { UNAVAILABLE, EMPTY, FAILED }

data class MessageTtsUiState(
    val loadingMessageIndex: Int? = null,
    val playingMessageIndex: Int? = null,
    val error: MessageTtsError? = null,
)

/**
 * 单条消息朗读：在线 TTS 合成 + MediaPlayer 播放。
 *
 * 播放器放在 ViewModel 中，消息列表重组不会打断正在朗读的音频；
 * 离开聊天页时 onCleared 释放播放器并删除缓存文件。
 */
@HiltViewModel
class MessageTtsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val audioService: SpeechSynthesisService,
) : ViewModel() {

    private val _state = MutableStateFlow(MessageTtsUiState())
    val state: StateFlow<MessageTtsUiState> = _state.asStateFlow()

    private var job: Job? = null
    private var player: MediaPlayer? = null
    private val cache by lazy { ReadAloudCache(context.cacheDir) }

    fun speak(messageIndex: Int, text: String) {
        val spoken = text.trim()
        if (spoken.isEmpty()) {
            _state.update { it.copy(error = MessageTtsError.EMPTY) }
            return
        }
        if (_state.value.playingMessageIndex == messageIndex ||
            _state.value.loadingMessageIndex == messageIndex
        ) {
            stop()
            return
        }
        stop()
        _state.update {
            it.copy(loadingMessageIndex = messageIndex, playingMessageIndex = null, error = null)
        }
        val playback = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            try {
                if (!audioService.isAvailable()) {
                    _state.update {
                        it.copy(loadingMessageIndex = null, error = MessageTtsError.UNAVAILABLE)
                    }
                    return@launch
                }
                val bytes = withContext(Dispatchers.IO) {
                    audioService.synthesize(spoken.take(MAX_TTS_CHARS))
                }
                if (bytes.isEmpty()) error("TTS 返回空音频")
                // DeepSeek 返回 WAV，OpenAI 兼容多返回 MP3；MediaPlayer 依据文件头/扩展名选择解析器。
                val ext = if (bytes.size >= 4 && bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray())) {
                    "wav"
                } else {
                    "mp3"
                }
                withTtsPlaybackLease(Dispatchers.IO, { cache.create(ReadAloudCache.Source.CHAT, ext, bytes) }) { lease ->
                    try {
                        play(lease.file, messageIndex)
                        awaitCancellation()
                    } finally {
                        // A stale synthesis or player must not release the next message's player.
                        if (job === owner) releasePlayer()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (job !== owner) return@launch
                _state.update {
                    it.copy(
                        loadingMessageIndex = null,
                        playingMessageIndex = null,
                        error = MessageTtsError.FAILED,
                    )
                }
            }
        }
        // Main.immediate may run playback before a regular launch returns its job.
        job = playback
        playback.start()
    }

    fun stop() {
        endPlayback()
        _state.update { it.copy(loadingMessageIndex = null, playingMessageIndex = null) }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    private fun play(file: File, messageIndex: Int) {
        val mediaPlayer = MediaPlayer()
        player = mediaPlayer
        mediaPlayer.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        mediaPlayer.setDataSource(file.absolutePath)
        mediaPlayer.setOnPreparedListener { prepared ->
            if (player !== prepared) return@setOnPreparedListener
            _state.update {
                it.copy(loadingMessageIndex = null, playingMessageIndex = messageIndex)
            }
            prepared.start()
        }
        mediaPlayer.setOnCompletionListener { completed ->
            if (player === completed) finishPlayback()
        }
        mediaPlayer.setOnErrorListener { failed, _, _ ->
            if (player === failed) finishPlayback(error = true)
            true
        }
        mediaPlayer.prepareAsync()
    }

    private fun finishPlayback(error: Boolean = false) {
        endPlayback()
        _state.update {
            it.copy(
                loadingMessageIndex = null,
                playingMessageIndex = null,
                error = if (error) MessageTtsError.FAILED else it.error,
            )
        }
    }

    private fun endPlayback() {
        releasePlayer()
        val owner = job
        job = null
        owner?.cancel()
    }

    private fun releasePlayer() {
        val current = player
        player = null
        runCatching { current?.release() }
    }

    override fun onCleared() {
        stop()
        super.onCleared()
    }

    private companion object {
        const val MAX_TTS_CHARS = 4000
    }
}

/** Scope the lease to one playback job, even if cancellation wins the IO-to-main handoff. */
internal suspend fun <Lease : AutoCloseable> withTtsPlaybackLease(
    io: CoroutineDispatcher,
    acquire: () -> Lease,
    use: suspend (Lease) -> Unit,
) {
    var acquired: Lease? = null
    try {
        val lease = withContext(io) { acquire().also { acquired = it } }
        currentCoroutineContext().ensureActive()
        use(lease)
    } finally {
        withContext(NonCancellable + io) { acquired?.close() }
    }
}
