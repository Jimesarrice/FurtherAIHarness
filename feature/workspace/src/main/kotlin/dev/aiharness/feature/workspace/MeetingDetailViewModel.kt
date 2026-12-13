package dev.aiharness.feature.workspace

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.data.todo.TodoRepository
import dev.aiharness.core.engine.SpeechSynthesisService
import dev.aiharness.core.workspace.MEETING_SUMMARY_TEMPLATE
import dev.aiharness.core.workspace.MeetingScheduleDraft
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.core.workspace.WorkspaceStore
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class MeetingDetailError { LOAD_FAILED, TRANSCRIPT_EMPTY, SUMMARY_FAILED, TTS_UNAVAILABLE, TTS_FAILED, DELETE_FAILED }

data class MeetingDetailUiState(
    val meeting: MeetingView? = null,
    val summary: String = "",
    val generating: Boolean = false,
    val speaking: Boolean = false,
    val deleting: Boolean = false,
    val ttsAudio: ByteArray? = null,
    val error: MeetingDetailError? = null,
    val actions: MeetingActionPreviewState = MeetingActionPreviewState(),
    val meetingTodos: MeetingTodoUiState = MeetingTodoUiState(),
    val meetingSchedule: MeetingScheduleUiState = MeetingScheduleUiState(),
    // Each load replaces the display source, even with identical text. Summary-only updates do not.
    internal val transcriptRevision: Any = Any(),
)

@HiltViewModel
class MeetingDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val store: WorkspaceStore,
    private val aiRunner: DocumentAiRunner,
    private val audioService: SpeechSynthesisService,
    actionExtractor: MeetingActionExtractor,
    todoRepository: TodoRepository,
) : ViewModel() {

    val meetingId: String = savedStateHandle.get<String>("meetingId").orEmpty()

    private val _state = MutableStateFlow(MeetingDetailUiState())
    val state: StateFlow<MeetingDetailUiState> = _state.asStateFlow()
    private val meetingTodos = MeetingTodoController(store, todoRepository, viewModelScope) { todos ->
        _state.update { it.copy(meetingTodos = todos) }
    }
    private val meetingSchedule = MeetingScheduleController(meetingId, store, viewModelScope) { schedule ->
        _state.update { it.copy(meetingSchedule = schedule) }
    }
    private val actionPreview = MeetingActionPreviewController(meetingId, store, actionExtractor, viewModelScope) { preview ->
        _state.update { it.copy(actions = preview) }
        meetingTodos.onPreview(preview)
        meetingSchedule.onPreview(preview)
    }

    fun prepareActions() { if (!meetingTodos.hasEditor && !meetingSchedule.hasEditor) actionPreview.prepare() }
    internal fun confirmActions(identity: MeetingActionConfirmationIdentity) = actionPreview.confirm(identity)
    internal fun dismissActionConfirmation(identity: MeetingActionConfirmationIdentity) = actionPreview.dismissConfirmation(identity)
    fun cancelActions() = actionPreview.cancelBusy()
    fun attachActions() { meetingTodos.attachPage(); meetingSchedule.attachPage() }
    fun closeActions() { meetingSchedule.detachPage(); meetingTodos.detachPage(); actionPreview.close() }
    fun editCandidateSchedule(id: MeetingScheduleCandidateId) { if (!meetingTodos.hasEditor) meetingSchedule.open(id) }
    fun editScheduleField(field: MeetingScheduleField, value: String) = meetingSchedule.edit(field, value)
    fun chooseScheduleOffset(endpoint: MeetingScheduleDraft.Endpoint, offset: ZoneOffset) = meetingSchedule.chooseOffset(endpoint, offset)
    fun reviewCandidateSchedule() = meetingSchedule.review()
    internal fun requestScheduleCalendarHandoff(editor: MeetingScheduleEditor) = meetingSchedule.requestCalendarHandoff(editor)
    internal fun confirmScheduleCalendarHandoff(confirmation: MeetingScheduleCalendarConfirmation, handoff: MeetingScheduleCalendarHandoff) =
        meetingSchedule.confirmCalendarHandoff(confirmation, handoff)
    internal fun dismissScheduleCalendarHandoff(confirmation: MeetingScheduleCalendarConfirmation) = meetingSchedule.dismissCalendarHandoff(confirmation)
    internal fun cancelScheduleCalendarHandoff() = meetingSchedule.cancelCalendarHandoff()
    fun backToScheduleEdit() = meetingSchedule.backToEdit()
    fun requestCloseScheduleEditor(): Boolean = meetingSchedule.requestClose()
    fun keepScheduleDraft() = meetingSchedule.keepEditing()
    fun discardScheduleDraft() = meetingSchedule.discard()
    fun editCandidateTodo(index: Int) { if (!meetingSchedule.hasEditor) meetingTodos.open(index) }
    fun editTodoTitle(title: String) = meetingTodos.edit(title = title)
    fun editTodoNote(note: String) = meetingTodos.edit(note = note)
    fun reviewCandidateTodo() = meetingTodos.review()
    fun confirmCandidateTodo(review: MeetingTodoReviewIdentity) = meetingTodos.confirmCreate(review)
    fun requestCloseTodoEditor(): Boolean = meetingTodos.requestClose()
    fun keepTodoDraft() = meetingTodos.keepEditing()
    fun discardTodoDraft() = meetingTodos.discard()
    fun restoreTodoDraft() { if (!meetingSchedule.hasEditor) meetingTodos.restoreDraft() }
    fun backToTodoEdit() = meetingTodos.backToEdit()

    init {
        load()
    }

    fun load() {
        if (meetingId.isBlank()) {
            _state.update { it.copy(error = MeetingDetailError.LOAD_FAILED) }
            return
        }
        viewModelScope.launch {
            try {
                val meeting = store.readMeeting(meetingId)
                actionPreview.sourceLoaded(meeting)
                _state.update {
                    it.copy(
                        meeting = meeting,
                        transcriptRevision = Any(),
                        summary = meeting?.summary.orEmpty(),
                        error = if (meeting == null) MeetingDetailError.LOAD_FAILED else null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                meetingSchedule.sourceLoaded(null)
                _state.update { it.copy(error = MeetingDetailError.LOAD_FAILED) }
            }
        }
    }

    fun delete(onRemoved: () -> Unit) {
        val current = _state.value
        val meeting = current.meeting ?: return
        if (current.deleting || current.generating || current.speaking || current.ttsAudio != null) return
        _state.update { it.copy(deleting = true, error = null) }
        viewModelScope.launch {
            try {
                store.deleteMeeting(meeting.id)
                actionPreview.sourceLoaded(null)
                _state.update { it.copy(meeting = null, summary = "", transcriptRevision = Any()) }
                onRemoved()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(error = MeetingDetailError.DELETE_FAILED) }
            } finally {
                _state.update { it.copy(deleting = false) }
            }
        }
    }

    fun generateSummary() {
        if (_state.value.generating || _state.value.deleting) return
        val meeting = _state.value.meeting ?: return
        if (meeting.transcript.isBlank()) {
            _state.update { it.copy(error = MeetingDetailError.TRANSCRIPT_EMPTY) }
            return
        }
        _state.update { it.copy(generating = true, error = null) }
        viewModelScope.launch {
            try {
                val prompt = "$MEETING_SUMMARY_TEMPLATE\n\n${meeting.transcript}"
                val summary = aiRunner.generate(prompt).trim().also { require(it.isNotEmpty()) }
                val updated = store.updateMeetingSummary(meeting.id, summary)
                if (updated != null) meetingSchedule.sourceLoaded(updated)
                val displayed = updated ?: meeting.copy(summary = summary)
                _state.update {
                    val previous = it.meeting
                    val sameTranscript = previous?.id == displayed.id && previous.createdAt == displayed.createdAt &&
                        previous.transcript == displayed.transcript
                    it.copy(
                        meeting = displayed,
                        transcriptRevision = if (sameTranscript) it.transcriptRevision else Any(),
                        summary = summary,
                        generating = false,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(error = MeetingDetailError.SUMMARY_FAILED) }
            } finally {
                _state.update { it.copy(generating = false) }
            }
        }
    }

    /** 在线 TTS：优先朗读纪要，没有纪要时朗读转写稿。 */
    fun speak() {
        if (_state.value.speaking || _state.value.ttsAudio != null || _state.value.deleting) return
        val text = _state.value.summary.ifBlank { _state.value.meeting?.transcript.orEmpty() }.trim()
        if (text.isEmpty()) {
            _state.update { it.copy(error = MeetingDetailError.TRANSCRIPT_EMPTY) }
            return
        }
        _state.update { it.copy(speaking = true, error = null) }
        viewModelScope.launch {
            try {
                if (!audioService.isAvailable()) {
                    _state.update { it.copy(error = MeetingDetailError.TTS_UNAVAILABLE) }
                    return@launch
                }
                val audio = audioService.synthesize(text)
                _state.update { it.copy(speaking = false, ttsAudio = audio) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(error = MeetingDetailError.TTS_FAILED) }
            } finally {
                _state.update { it.copy(speaking = false) }
            }
        }
    }

    fun clearTtsAudio(consumed: ByteArray? = _state.value.ttsAudio) = _state.update {
        if (it.ttsAudio === consumed) it.copy(ttsAudio = null) else it
    }

    fun reportTtsFailure() = _state.update { it.copy(error = MeetingDetailError.TTS_FAILED) }
}
