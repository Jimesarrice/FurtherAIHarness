package dev.aiharness.feature.chat

import androidx.annotation.MainThread
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import dev.aiharness.core.data.settings.FlatSessionSort
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import dev.aiharness.core.data.archive.SessionWriteBarrier
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.session.SessionDraft
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class SessionsViewModel @Inject constructor(
    private val store: ChatStore,
    private val localModels: LocalChatModelSource,
) : ViewModel() {

    private val _state = MutableStateFlow(SessionsUiState())
    val state: StateFlow<SessionsUiState> = _state.asStateFlow()

    private class QueuedWrite(val lease: AutoCloseable?, val work: suspend () -> Unit)
    private val writes = kotlinx.coroutines.channels.Channel<QueuedWrite>(
        kotlinx.coroutines.channels.Channel.UNLIMITED, onUndeliveredElement = { it.lease?.close() },
    )
    private val unsavedDrafts = mutableMapOf<String, AutoCloseable>()

    private fun enqueue(lease: AutoCloseable? = null, work: suspend () -> Unit): Boolean =
        writes.trySend(QueuedWrite(lease, work)).isSuccess.also { if (!it) lease?.close() }

    private fun reserveWrite(id: String): AutoCloseable? = SessionWriteBarrier.tryWrite(id).also { lease ->
        if (lease == null) _state.update { it.copy(error = ChatError.SEND_FAILED) }
    }

    private fun reserveDraft(id: String): Boolean {
        if (id in unsavedDrafts) return true
        val lease = reserveWrite(id) ?: return false
        unsavedDrafts[id] = lease
        return true
    }

    override fun onCleared() {
        writes.cancel()
        unsavedDrafts.values.forEach { it.close() }
        unsavedDrafts.clear()
        super.onCleared()
    }
    private var visibleSessionId: String? = null
    private var visibleSessionVersion = 0L
    private val requestedDrafts = mutableMapOf<String, SessionDraft>()
    private val draftVersions = mutableMapOf<String, Long>()
    private val loadingDrafts = mutableSetOf<String>()
    private val restoredDraftsNeedingReload = mutableSetOf<String>()

    private fun nextDraftVersion(id: String): Long = (draftVersions.getOrDefault(id, 0) + 1).also { draftVersions[id] = it }

    private fun publishDraft(id: String, draft: SessionDraft) {
        requestedDrafts[id] = draft
        unsavedDrafts.remove(id)?.close()
        _state.update { it.copy(drafts = it.drafts + (id to draft.text), draftSnapshots = it.draftSnapshots + (id to draft),
            pendingDraftIds = it.pendingDraftIds - id) }
    }

    private var explicitlySelectedModel: String? = null

    init {
        // One queue serializes typing, send consumption and leave cleanup, and survives chat VM removal.
        viewModelScope.launch {
            for (write in writes) {
                try { write.work() }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { _state.update { it.copy(error = ChatError.SEND_FAILED) } }
                finally { write.lease?.close() }
            }
        }
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                store.observeEnabledModels(), store.observeProviders(), localModels.observeModels(), store.observeProviderPreferences(),
            ) { models, providers, local, preferences ->
                val options = chatModelOptions(models, providers, local)
                val default = preferences.defaultOption(options, { it.modelEntityId }) {
                    // Keep the existing home fallback key for its synthetic on-device provider.
                    if (isLocalModel(it)) LocalChatModelSource.MODEL_PREFIX else it.provider.id
                }?.modelEntityId
                options to default
            }.collect { (options, default) ->
                _state.update { current -> current.copy(
                    models = options,
                    selectedModelId = explicitlySelectedModel?.takeIf { id -> options.any { it.modelEntityId == id } }
                        ?: default,
                ) }
            }
        }
        viewModelScope.launch {
            store.observeSessionHistory().collect { sessions ->
                val active = sessions.mapTo(hashSetOf()) { it.id }
                requestedDrafts.keys.filter { it !in active && it !in unsavedDrafts && it !in loadingDrafts }.forEach { forgetDraft(it) }
                _state.update { it.copy(sessions = sessions) }
                sessions.filter { it.id !in restoredDraftsNeedingReload && it.id !in requestedDrafts && loadingDrafts.add(it.id) }.forEach { session ->
                    val version = draftVersions.getOrDefault(session.id, 0)
                    enqueue {
                        try {
                            val draft = store.sessionDraft(session.id)
                            if (_state.value.sessions.any { it.id == session.id } &&
                                draftVersions.getOrDefault(session.id, 0) == version) publishDraft(session.id, draft)
                        } finally { loadingDrafts.remove(session.id) }
                    }
                }
            }
        }
        viewModelScope.launch {
            store.observeSessionGroups().collect { groups -> _state.update { it.copy(sessionGroups = groups) } }
        }
        viewModelScope.launch {
            store.observeSessionListPreferences().collect { preferences ->
                _state.update { it.copy(sessionListPreferences = preferences) }
            }
        }
        enqueue {
            store.observeSessions().first().filter { it.temporary && it.draftText.isBlank() && it.id != visibleSessionId }
                .forEach { cleanTemporary(it.id) }
        }
    }

    /** 新建会话后回到 UI 线程回调 id；标题先用占位，首条消息后由聊天层改名。 */
    fun createSession(initialDraft: String = "", onCreated: (String) -> Unit) =
        createSessionWithHandoff(initialDraft) { id, _ -> onCreated(id); false }

    /** Returning true transfers the lease to the host until its in-memory handoff is resolved. */
    fun createSessionWithHandoff(initialDraft: String = "", onCreated: (String, AutoCloseable) -> Boolean) {
        if (_state.value.creating) return
        val selectedModel = _state.value.selectedModelId
        _state.update { it.copy(creating = true, error = null) }
        viewModelScope.launch {
            try {
                // 新会话优先使用设置里的默认助手；没有则绑定通用助手。
                val assistants = store.observeAssistants().first()
                val preferred = store.settings().defaultAssistantId
                    ?.let { id -> assistants.firstOrNull { it.id == id } }
                val assistantId = (preferred ?: assistants.firstOrNull {
                    it.presetId == "preset-general" || it.id == "preset-general"
                } ?: assistants.firstOrNull())?.id
                val (session, lease) = store.createReservedSession("新会话", modelRef = selectedModel, assistantId = assistantId)
                var transferred = false
                try {
                    val draft = store.saveSessionDraft(session.id, SessionDraft(initialDraft, revision = UUID.randomUUID().toString()))
                    publishDraft(session.id, draft)
                    transferred = onCreated(session.id, lease)
                } finally {
                    if (!transferred) lease.close()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(error = ChatError.SEND_FAILED) }
            } finally {
                _state.update { it.copy(creating = false) }
            }
        }
    }

    fun selectModel(id: String) {
        if (_state.value.models.any { it.modelEntityId == id }) {
            explicitlySelectedModel = id
            _state.update { it.copy(selectedModelId = id) }
        }
    }

    fun updateDraft(id: String, text: String) = updateDraftFromHost(id, text, emptySet())

    @MainThread
    fun isCurrentSendDraft(id: String, displayed: SessionDraft): Boolean =
        readyDraft(id) == displayed

    private fun readyDraft(id: String): SessionDraft? {
        if (id in restoredDraftsNeedingReload) return null
        val current = _state.value
        return current.draftSnapshots[id]?.takeIf {
            current.sessions.any { session -> session.id == id } && id !in current.pendingDraftIds &&
                id !in current.savingRecordingDraftIds && current.drafts[id] == it.text && requestedDrafts[id] == it
        }
    }

    /** Reserve and append to the latest restored draft, without sending or authorizing upload. */
    @MainThread
    fun appendRecordingDraft(
        id: String,
        finalText: String,
        expectedRevision: String,
        isCurrentPage: () -> Boolean,
        onResult: (RecordingDraftResult) -> Unit,
    ) {
        appendRecordingDraftSnapshot(id, finalText, expectedRevision, isCurrentPage) { result, _ -> onResult(result) }
    }

    @MainThread
    fun appendRecordingDraftSnapshot(
        id: String,
        finalText: String,
        expectedRevision: String,
        isCurrentPage: () -> Boolean,
        onResult: (RecordingDraftResult, SessionDraft?) -> Unit,
    ) {
        val base = readyDraft(id)
        val text = finalText.trim()
        if (visibleSessionId != id || !isCurrentPage() || base == null ||
            base.revision != expectedRevision || text.isEmpty()
        ) {
            onResult(RecordingDraftResult.CONFLICT, null)
            return
        }
        val lease = reserveWrite(id) ?: run {
            onResult(RecordingDraftResult.CONFLICT, null)
            return
        }
        val visibleVersion = visibleSessionVersion
        val version = nextDraftVersion(id)
        val separator = if (base.text.isEmpty() || base.text.endsWith('\n')) "" else "\n"
        val next = SessionDraft(base.text + separator + text, base.localSources + LocalContentSource.RECORDING,
            UUID.randomUUID().toString())
        _state.update { it.copy(pendingDraftIds = it.pendingDraftIds + id,
            savingRecordingDraftIds = it.savingRecordingDraftIds + id) }
        val enqueued = enqueue(lease) {
            var result = RecordingDraftResult.CONFLICT
            var snapshot: SessionDraft? = null
            try {
                if (visibleSessionVersion == visibleVersion && isCurrentPage() && draftVersions[id] == version) {
                    val saved = store.saveSessionDraftIfUnchanged(id, base, next)
                    if (saved != null) {
                        if (draftVersions[id] == version) publishDraft(id, saved)
                        result = RecordingDraftResult.SAVED
                        snapshot = saved
                    } else if (draftVersions[id] == version) {
                        // A different writer won. Invalidate the stale snapshot even if reload fails.
                        requestedDrafts.remove(id)
                        _state.update { it.copy(draftSnapshots = it.draftSnapshots - id) }
                        val current = store.sessionDraft(id)
                        if (draftVersions[id] == version) publishDraft(id, current)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                result = RecordingDraftResult.FAILED
            } finally {
                finishRecordingDraftWrite(id)
            }
            onResult(result, snapshot)
        }
        if (!enqueued) {
            finishRecordingDraftWrite(id)
            onResult(RecordingDraftResult.FAILED, null)
        }
    }

    private fun finishRecordingDraftWrite(id: String) {
        _state.update { it.copy(pendingDraftIds = it.pendingDraftIds - id,
            savingRecordingDraftIds = it.savingRecordingDraftIds - id) }
    }

    /** Source-bearing replacement for trusted hosts. Does not send or grant online authorization. */
    fun updateRecordingDraft(id: String, text: String) = updateDraftFromHost(id, text, setOf(LocalContentSource.RECORDING))

    fun updateDraftFromHost(id: String, text: String, localSources: Set<LocalContentSource>) {
        // Ignore stale IME callbacks during append or before the restored draft and its provenance are loaded.
        if (id in restoredDraftsNeedingReload || id in _state.value.savingRecordingDraftIds || !reserveDraft(id)) return
        val previous = requestedDrafts[id] ?: _state.value.draftSnapshots[id]
        val draft = SessionDraft(text, if (text.isEmpty()) emptySet() else previous?.localSources.orEmpty() + localSources,
            UUID.randomUUID().toString())
        requestedDrafts[id] = draft
        val version = nextDraftVersion(id)
        _state.update { current -> current.copy(
            // Keep keyboard composition immediate; host-sourced updates wait for durable metadata.
            drafts = if (localSources.isEmpty()) current.drafts + (id to text) else current.drafts,
            pendingDraftIds = current.pendingDraftIds + id,
        ) }
        // Check the actual session under the lease. The UI list may not yet contain a newly
        // created session (or any session during initial draft restoration).
        enqueue {
            if (!store.hasActiveSession(id)) {
                if (draftVersions[id] == version) {
                    unsavedDrafts.remove(id)?.close()
                    forgetDraft(id)
                }
                return@enqueue
            }
            // A sendable snapshot is published only after both text and sources are durable.
            val saved = store.saveSessionDraft(id, draft)
            if (draftVersions[id] == version) publishDraft(id, saved)
        }
    }

    fun consumeDraft(id: String, sentText: String? = null, expectedRevision: String? = null) {
        if (id in restoredDraftsNeedingReload || id in _state.value.savingRecordingDraftIds) return
        val expected = requestedDrafts[id] ?: _state.value.draftSnapshots[id] ?: return
        val published = _state.value.draftSnapshots[id]
        if (sentText != null && (expected.text != sentText || expectedRevision == null && published?.revision != expected.revision) ||
            expectedRevision != null && expected.revision != expectedRevision) return
        if (!reserveDraft(id)) return
        val version = nextDraftVersion(id)
        _state.update { it.copy(drafts = it.drafts + (id to ""), pendingDraftIds = it.pendingDraftIds + id) }
        // The consumed version no longer contributes sources to edits queued after this callback.
        requestedDrafts[id] = SessionDraft(revision = UUID.randomUUID().toString())
        // Read/check again in the store transaction; old callbacks cannot clear a newer persisted draft.
        enqueue {
            store.consumeSessionDraft(id, expected)
            if (draftVersions[id] == version) publishDraft(id, store.sessionDraft(id))
        }
    }

    /** Only explicit navigation calls this; visibility restoration and background work do not. */
    fun onSessionOpened(id: String) {
        val lease = reserveWrite(id) ?: return
        enqueue(lease) {
            if (id in restoredDraftsNeedingReload) reloadRestoredDraft(id)
            store.markSessionUsed(id)
        }
    }

    fun onVisibleSessionChanged(id: String?) {
        val previous = visibleSessionId
        if (previous != id) visibleSessionVersion++
        visibleSessionId = id
        if (previous != null && previous != id) {
            // Keep a stale, queued leave from crossing an archive/restore of the same ID.
            val queued = SessionWriteBarrier.tryWrite(previous) ?: return
            enqueue(queued) {
                queued.close()
                if (_state.value.drafts[previous].orEmpty().isBlank()) cleanTemporary(previous)
            }
        }
    }

    fun renameSession(id: String, title: String, onRenamed:()->Unit = {}) {
        val name=title.trim().take(120)
        if(name.isBlank())return
        val lease = reserveWrite(id) ?: return
        enqueue(lease) { store.renameSession(id,name);onRenamed() }
    }

    suspend fun previewDeletion(id:String)=store.previewDeletion(id)

    /** Called inside deleteWhenIdle/removeWhenIdle. An absent row is not a successful removal. */
    suspend fun deleteConfirmed(id: String, fingerprint: String): Boolean {
        if (!store.hasActiveSession(id)) return false
        store.deleteConfirmed(id, fingerprint)
        if (store.hasActiveSession(id)) return false
        forgetDraft(id)
        restoredDraftsNeedingReload.remove(id)
        return true
    }

    fun observeHasUserInput(id: String) = store.observeHasUserInput(id)

    fun createGroup(name: String) { enqueue { store.createSessionGroup(name) } }
    fun setGroupingEnabled(enabled: Boolean) { enqueue { store.setSessionGroupingEnabled(enabled) } }
    fun setFlatSort(sort: FlatSessionSort) { enqueue { store.setFlatSessionSort(sort) } }
    fun setGroupCollapsed(id: String, collapsed: Boolean) { enqueue { store.setSessionGroupCollapsed(id, collapsed) } }

    fun assignGroup(id: String, groupId: String?, beforeFirstInput: Boolean = false) {
        val lease = reserveWrite(id) ?: return
        enqueue(lease) {
            if (beforeFirstInput) store.setSessionGroupBeforeFirstInput(id, groupId)
            else check(store.setSessionGroup(id, groupId) == 1)
        }
    }

    fun moveGroup(id: String, delta: Int) {
        enqueue {
            val full = projectSessionList(emptyList(), store.observeSessionGroups().first(),
                dev.aiharness.core.data.settings.SessionListPreferences(), "") as SessionListProjection.Grouped
            full.groups.map { it.group.id }.moveSessionOrder(id, delta)?.let { check(store.saveSessionGroupOrder(it)) }
        }
    }

    fun moveSession(id: String, delta: Int) {
        enqueue {
            val full = projectSessionList(store.observeSessionHistory().first(), emptyList(),
                dev.aiharness.core.data.settings.SessionListPreferences(groupingEnabled = false, flatSort = FlatSessionSort.MANUAL),
                "") as SessionListProjection.Flat
            full.sessions.map { it.id }.moveSessionOrder(id, delta)?.let { check(store.saveSessionOrder(it)) }
        }
    }

    private suspend fun cleanTemporary(id: String) {
        if (visibleSessionId == id) return
        val lease = try { SessionWriteBarrier.exclusive(id) } catch (_: SessionWriteBarrier.Busy) { return }
        lease.use { if (visibleSessionId != id) store.deleteEmptyTemporarySession(id) }
    }

    private fun forgetDraft(id: String) {
        requestedDrafts.remove(id)
        nextDraftVersion(id) // Invalidate a queued read from the previous incarnation.
        _state.update { it.copy(drafts=it.drafts-id,draftSnapshots=it.draftSnapshots-id,pendingDraftIds=it.pendingDraftIds-id) }
    }

    /** Call on successful restore before opening the same ID; do not reuse cached composer state. */
    suspend fun reloadRestoredDraft(id: String) {
        restoredDraftsNeedingReload.add(id)
        val lease = reserveWrite(id) ?: throw SessionWriteBarrier.Busy()
        lease.use {
            forgetDraft(id)
            val version = draftVersions.getValue(id)
            val draft = store.sessionDraft(id)
            if (draftVersions[id] == version) publishDraft(id, draft)
            restoredDraftsNeedingReload.remove(id)
        }
    }

    fun clearError() = _state.update { it.copy(error = null) }
}
