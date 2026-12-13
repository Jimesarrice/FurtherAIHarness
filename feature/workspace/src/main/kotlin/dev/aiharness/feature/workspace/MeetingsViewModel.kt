package dev.aiharness.feature.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.engine.OnlineAudioService
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.core.workspace.WorkspaceStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class MeetingError {
    TITLE_REQUIRED,
    TRANSCRIPT_REQUIRED,
    LOAD_FAILED,
    SAVE_FAILED,
    AUDIO_UNAVAILABLE,
    AUDIO_PRIVACY_BLOCKED,
    AUDIO_FAILED,
}

data class MeetingsUiState(
    val meetings: List<MeetingView> = emptyList(),
    val creating: Boolean = false,
    val newTitle: String = "",
    val newTranscript: String = "",
    val saving: Boolean = false,
    val transcribing: Boolean = false,
    val error: MeetingError? = null,
)

@HiltViewModel
class MeetingsViewModel @Inject constructor(
    private val store: WorkspaceStore,
    private val audioService: OnlineAudioService,
    private val settings: dev.aiharness.core.data.settings.SettingsStore? = null,
) : ViewModel() {

    private val _state = MutableStateFlow(MeetingsUiState())
    val state: StateFlow<MeetingsUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            try {
                _state.update { it.copy(meetings = store.listMeetings(), error = null) }
            } catch (_: Exception) {
                _state.update { it.copy(error = MeetingError.LOAD_FAILED) }
            }
        }
    }

    fun startCreate() = _state.update {
        it.copy(creating = true, newTitle = "", newTranscript = "", error = null)
    }

    fun cancelCreate() = _state.update { it.copy(creating = false) }

    fun updateTitle(value: String) = _state.update { it.copy(newTitle = value, error = null) }

    fun updateTranscript(value: String) = _state.update { it.copy(newTranscript = value, error = null) }

    /** 在线 ASR：把导入的音频转成转写稿；失败给出可读错误，不回退本地。 */
    fun transcribe(audio: ByteArray, fileName: String, mimeType: String) {
        if (_state.value.transcribing) return
        viewModelScope.launch {
            if (settings?.settings?.first()?.meetingCloudAudioEnabled == false) {
                _state.update { it.copy(error = MeetingError.AUDIO_PRIVACY_BLOCKED) }
                return@launch
            }
            if (!audioService.isAvailable()) {
                _state.update { it.copy(error = MeetingError.AUDIO_UNAVAILABLE) }
                return@launch
            }
            _state.update { it.copy(transcribing = true, error = null) }
            try {
                val text = audioService.transcribe(audio, fileName, mimeType).trim()
                if (text.isEmpty()) {
                    _state.update { it.copy(transcribing = false, error = MeetingError.AUDIO_FAILED) }
                    return@launch
                }
                _state.update { current ->
                    val merged = listOf(current.newTranscript.trim(), text)
                        .filter { it.isNotEmpty() }
                        .joinToString("\n\n")
                    current.copy(
                        newTranscript = merged,
                        newTitle = current.newTitle.ifBlank {
                            fileName.substringBeforeLast('.').take(40)
                        },
                        transcribing = false,
                    )
                }
            } catch (_: Exception) {
                _state.update { it.copy(transcribing = false, error = MeetingError.AUDIO_FAILED) }
            }
        }
    }

    fun create(onCreated: (String) -> Unit) {
        val title = _state.value.newTitle.trim()
        val transcript = _state.value.newTranscript.trim()
        if (title.isEmpty()) {
            _state.update { it.copy(error = MeetingError.TITLE_REQUIRED) }
            return
        }
        if (transcript.isEmpty()) {
            _state.update { it.copy(error = MeetingError.TRANSCRIPT_REQUIRED) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(saving = true, error = null) }
            try {
                val meeting = store.createMeeting(title, transcript)
                _state.update { it.copy(saving = false, creating = false) }
                refresh()
                onCreated(meeting.id)
            } catch (_: Exception) {
                _state.update { it.copy(saving = false, error = MeetingError.SAVE_FAILED) }
            }
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            try {
                store.deleteMeeting(id)
                refresh()
            } catch (_: Exception) {
                _state.update { it.copy(error = MeetingError.SAVE_FAILED) }
            }
        }
    }
}
