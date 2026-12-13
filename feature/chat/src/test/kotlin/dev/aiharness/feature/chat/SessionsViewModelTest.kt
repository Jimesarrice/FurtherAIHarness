package dev.aiharness.feature.chat

import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.engine.LocalContentSource.RECORDING
import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_QWEN
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_STREAMING
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.SessionDraft
import dev.aiharness.feature.chat.ChatStreamingDictationSource.Event
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SessionsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun `new chat uses default model and falls back within preferred provider`() = runTest(dispatcher) {
        val a = dev.aiharness.core.data.db.ProviderEntity("a", "A", "openai", "https://a.example", null, createdAt = 0)
        val b = a.copy(id = "b", name = "B")
        val a1 = dev.aiharness.core.data.db.ModelEntity("a1", "a", "first", "First", addedAt = 1)
        val b1 = a1.copy(id = "b1", providerId = "b")
        val b2 = b1.copy(id = "b2", modelId = "second")
        val store = FakeChatStore(emptyList(), listOf(a1, b1, b2), listOf(a, b))
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        val preferred = dev.aiharness.core.data.settings.ProviderPreferences(defaultProviderId = "b", defaultModelId = "b2")
        store.providerPreferences.value = preferred
        advanceUntilIdle()
        assertEquals(listOf("a1", "b1", "b2"), vm.state.value.models.map { it.modelEntityId })
        vm.createSession {}
        advanceUntilIdle()
        assertEquals("b2", store.sessionsFlow.value.single().modelRef)
        store.modelsFlow.value = listOf(a1, b1)
        advanceUntilIdle()
        assertEquals("b1", vm.state.value.selectedModelId)
        store.providerPreferences.value = preferred.copy(defaultProviderId = "deleted")
        advanceUntilIdle()
        assertEquals("a1", vm.state.value.selectedModelId)
    }

    @Test fun `projection observes group preferences and only explicit open marks recency`() = runTest(dispatcher) {
        val first = SessionEntity("a", null, "First", null, createdAt = 0, updatedAt = 1, groupId = "g", manualPosition = 1)
        val second = first.copy(id = "b", title = "Second", groupId = null, lastUsedAt = 2, manualPosition = 0)
        val fake = FakeChatStore(listOf(first, second), emptyList(), emptyList())
        val group = dev.aiharness.core.data.db.SessionGroupEntity("g", "Fixture group", 0)
        val preferences = kotlinx.coroutines.flow.MutableStateFlow(dev.aiharness.core.data.settings.SessionListPreferences())
        val opened = mutableListOf<String>()
        val store = object : ChatStore by fake {
            override fun observeSessionGroups() = flowOf(listOf(group))
            override fun observeSessionListPreferences() = preferences
            override suspend fun markSessionUsed(id: String) { opened += id }
        }
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        advanceUntilIdle()
        val grouped = vm.state.value.sessionList() as SessionListProjection.Grouped
        assertEquals(listOf(first), grouped.groups.single().sessions)
        assertEquals(listOf(second), grouped.ungrouped)
        vm.onVisibleSessionChanged("a")
        vm.updateDraft("a", "new draft")
        advanceUntilIdle()
        assertTrue(opened.isEmpty())
        vm.onSessionOpened("a")
        preferences.value = preferences.value.copy(groupingEnabled = false, flatSort = dev.aiharness.core.data.settings.FlatSessionSort.MANUAL)
        advanceUntilIdle()
        val flat = vm.state.value.sessionList() as SessionListProjection.Flat
        assertEquals(listOf("b", "a"), flat.sessions.map { it.id })
        assertEquals(listOf("a"), opened)
    }

    @Test fun `archive cannot pass a draft accepted before the writer runs`() = runTest(dispatcher) {
        val row = SessionEntity("archive-fence-draft", null, "Fixture", null, createdAt = 1, updatedAt = 1)
        val store = FakeChatStore(listOf(row), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        val barrier = dev.aiharness.core.data.archive.SessionWriteBarrier
        advanceUntilIdle()
        vm.updateDraft(row.id, "queued but not written")
        kotlin.test.assertFailsWith<dev.aiharness.core.data.archive.SessionWriteBarrier.Busy> { barrier.exclusive(row.id) }
        assertEquals("", store.sessionsFlow.value.single().draftText)
        advanceUntilIdle()
        barrier.exclusive(row.id).use {
            vm.updateDraft(row.id, "blocked edit")
            assertEquals("queued but not written", vm.state.value.drafts[row.id])
        }
        assertEquals("queued but not written", store.sessionsFlow.value.single().draftText)
    }

    @Test fun `draft submitted against a stale list after archive cannot write or hold a lease`() = runTest(dispatcher) {
        val row = SessionEntity("archive-draft-stale-list", null, "Fixture", null, createdAt = 1, updatedAt = 1)
        val store = FakeChatStore(listOf(row), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        val barrier = dev.aiharness.core.data.archive.SessionWriteBarrier
        advanceUntilIdle()
        barrier.exclusive(row.id).use { store.sessionsFlow.value = emptyList() }
        assertEquals(listOf(row), vm.state.value.sessions)
        vm.updateDraft(row.id, "stale callback")
        advanceUntilIdle()
        assertFalse(row.id in store.draftSnapshots)
        assertFalse(row.id in vm.state.value.pendingDraftIds)
        assertFalse(row.id in vm.state.value.drafts)
        barrier.exclusive(row.id).close()
    }

    @Test fun `a failed restore refresh retries on reopening only that session and preserves provenance`() = runTest(dispatcher) {
        val row = SessionEntity("restore-target", null, "Fixture", null, createdAt = 1, updatedAt = 1)
        val other = row.copy(id = "restore-other")
        val stale = SessionDraft("old", revision = "old-rev")
        val restored = SessionDraft("restored", setOf(RECORDING), "zip-rev")
        val untouched = SessionDraft("other", revision = "other-rev")
        val fake = FakeChatStore(listOf(row, other), emptyList(), emptyList())
        fake.draftSnapshots.putAll(mapOf(row.id to stale, other.id to untouched))
        val reads = mutableListOf<String>()
        val opened = mutableListOf<String>()
        var failRefresh = false
        val store = object : ChatStore by fake {
            override suspend fun sessionDraft(id: String): SessionDraft {
                reads += id
                if (id == row.id && failRefresh) error("synthetic refresh failure")
                return fake.sessionDraft(id)
            }
            override suspend fun markSessionUsed(id: String) { opened += id }
        }
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        advanceUntilIdle()
        assertTrue(vm.isCurrentSendDraft(row.id, stale))
        reads.clear()

        // Simulate a committed same-ID restore before the active-session collector updates.
        fake.draftSnapshots[row.id] = restored
        failRefresh = true
        kotlin.test.assertFailsWith<IllegalStateException> { vm.reloadRestoredDraft(row.id) }
        assertFalse(vm.isCurrentSendDraft(row.id, stale))
        vm.updateDraft(row.id, "late composer write")
        vm.consumeDraft(row.id, stale.text, stale.revision)
        failRefresh = false
        vm.onSessionOpened(other.id)
        advanceUntilIdle()
        assertEquals(listOf(row.id), reads)
        assertEquals(restored, fake.sessionDraft(row.id))
        assertEquals(untouched, vm.state.value.draftSnapshots.getValue(other.id))
        assertFalse(row.id in vm.state.value.draftSnapshots)

        vm.onSessionOpened(row.id)
        advanceUntilIdle()
        assertEquals(listOf(row.id, row.id), reads)
        assertEquals(listOf(other.id, row.id), opened)
        assertEquals(restored, vm.state.value.draftSnapshots.getValue(row.id))
        assertTrue(vm.isCurrentSendDraft(row.id, restored))
        assertEquals(untouched, fake.sessionDraft(other.id))
        vm.onSessionOpened(row.id)
        advanceUntilIdle()
        assertEquals(listOf(row.id, row.id), reads)
        vm.updateDraft(row.id, "edited restored draft")
        advanceUntilIdle()
        assertEquals(setOf(RECORDING), fake.sessionDraft(row.id).localSources)
    }

    @Test fun `rapid create taps reserve only one fresh session`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        val created = mutableListOf<String>()
        vm.createSession(onCreated = created::add)
        vm.createSession(onCreated = created::add)
        assertTrue(vm.state.value.creating)
        advanceUntilIdle()
        assertFalse(vm.state.value.creating)
        assertEquals(1, created.size)
        assertEquals(1, store.sessionsFlow.value.size)
    }
    @Test fun `leaving untouched new session removes it`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.createSession { vm.onVisibleSessionChanged(it) }
        advanceUntilIdle()
        vm.onVisibleSessionChanged(null)
        advanceUntilIdle()
        assertTrue(store.sessionsFlow.value.isEmpty())
    }

    @Test fun `immediate leave after typing persists exact draft and keeps session`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.createSession { vm.onVisibleSessionChanged(it) }
        advanceUntilIdle()
        val text = "  未发送的草稿\n第二行 _identifier_  "
        vm.updateDraft("new-session", "中间输入")
        vm.updateDraft("new-session", text)
        vm.onVisibleSessionChanged(null)
        advanceUntilIdle()
        assertEquals(text, store.sessionsFlow.value.single().draftText)
        val reopened = SessionsViewModel(store, FakeLocalChatModelSource())
        advanceUntilIdle()
        assertEquals(text, reopened.state.value.sessions.single().draftText)
    }

    @Test fun `erasing draft permits cleanup but submitted session survives`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.createSession { vm.onVisibleSessionChanged(it) }
        advanceUntilIdle()
        vm.updateDraft("new-session", "草稿")
        vm.consumeDraft("new-session")
        vm.onVisibleSessionChanged(null)
        advanceUntilIdle()
        assertEquals("", store.sessionsFlow.value.single().draftText)
        assertFalse(store.sessionsFlow.value.single().temporary)
        vm.onVisibleSessionChanged("new-session")
        vm.updateDraft("new-session", "后续草稿")
        vm.updateDraft("new-session", "")
        vm.onVisibleSessionChanged(null)
        advanceUntilIdle()
        assertEquals(1, store.sessionsFlow.value.size)
    }

    @Test fun `cleared unsent draft is deleted and old sessions are preserved`() = runTest(dispatcher) {
        val old = dev.aiharness.core.data.db.SessionEntity("old", null, "旧会话", null, createdAt = 0, updatedAt = 0)
        val store = FakeChatStore(listOf(old), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.createSession { vm.onVisibleSessionChanged(it) }
        advanceUntilIdle()
        vm.updateDraft("new-session", "a")
        vm.updateDraft("new-session", "")
        vm.onVisibleSessionChanged("old")
        vm.onVisibleSessionChanged(null)
        advanceUntilIdle()
        assertEquals(listOf(old), store.sessionsFlow.value)
    }

    @Test fun `persisted send keeps input typed during engine preparation`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.createSession { vm.onVisibleSessionChanged(it) }
        advanceUntilIdle()
        vm.updateDraft("new-session", "sent text")
        vm.updateDraft("new-session", "next question")
        vm.consumeDraft("new-session", "sent text")
        advanceUntilIdle()
        assertEquals("next question", store.sessionsFlow.value.single().draftText)
        assertEquals("next question", vm.state.value.drafts["new-session"])
    }

    @Test fun `startup removes abandoned empty drafts and retains typed ones`()=runTest(dispatcher){
        val empty=dev.aiharness.core.data.db.SessionEntity("empty",null,"新会话",null,createdAt=0,updatedAt=0,temporary=true)
        val draft=empty.copy(id="draft",draftText="保留草稿")
        val store=FakeChatStore(listOf(empty,draft),emptyList(),emptyList())
        val vm=SessionsViewModel(store,FakeLocalChatModelSource());advanceUntilIdle()
        assertEquals(listOf("draft"),vm.state.value.sessions.map{it.id})
    }

    @Test fun `rename trims title and preserves meeting and chat contents`() = runTest(dispatcher) {
        val meeting=dev.aiharness.core.data.db.SessionEntity("meeting",null,"会议",null,draftText="草稿",createdAt=0,updatedAt=0)
        val store=FakeChatStore(listOf(meeting),emptyList(),emptyList())
        val vm=SessionsViewModel(store,FakeLocalChatModelSource())
        var notified=false
        vm.renameSession("meeting","  周会  "){notified=true}
        advanceUntilIdle()
        assertEquals("周会",store.sessionsFlow.value.single().title)
        assertEquals("草稿",store.sessionsFlow.value.single().draftText)
        assertTrue(notified)
        vm.renameSession("meeting","  ");advanceUntilIdle()
        assertEquals("周会",store.sessionsFlow.value.single().title)
        vm.createSession {vm.onVisibleSessionChanged(it)};advanceUntilIdle()
        vm.updateDraft("new-session"," \n\t ");vm.onVisibleSessionChanged(null);advanceUntilIdle()
        assertEquals(listOf("meeting"),store.sessionsFlow.value.map{it.id})
    }

    @Test fun `recording draft is durable before publication and restores with conservative mixed sources`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.createSession { vm.onVisibleSessionChanged(it) }
        advanceUntilIdle()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        store.beforeDraftSave = { gate.await() }
        val text = "  合成听写\n保留正文  "
        vm.updateRecordingDraft("new-session", text)
        runCurrent()
        assertEquals("", vm.state.value.drafts["new-session"])
        gate.complete(Unit)
        advanceUntilIdle()
        val sources = setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING)
        assertEquals(text, store.sessionDraft("new-session").text)
        assertEquals(sources, vm.state.value.draftSnapshots.getValue("new-session").localSources)
        vm.updateDraft("new-session", "$text 手输")
        advanceUntilIdle()
        val restored = SessionsViewModel(store, FakeLocalChatModelSource())
        advanceUntilIdle()
        assertEquals("$text 手输", restored.state.value.drafts["new-session"])
        assertEquals(sources, restored.state.value.draftSnapshots.getValue("new-session").localSources)
        restored.updateDraft("new-session", "")
        restored.updateDraft("new-session", "无关键盘草稿")
        advanceUntilIdle()
        assertTrue(store.sessionDraft("new-session").localSources.isEmpty())
    }

    @Test fun `failed source save publishes neither new recording text nor a plain input`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.createSession { vm.onVisibleSessionChanged(it) }; advanceUntilIdle()
        vm.updateDraft("new-session", "原草稿"); advanceUntilIdle()
        store.failDraftSave = true
        vm.updateRecordingDraft("new-session", "失败的合成听写"); advanceUntilIdle()
        assertEquals("原草稿", vm.state.value.drafts["new-session"])
        assertEquals("原草稿", store.sessionDraft("new-session").text)
        assertEquals(ChatError.SEND_FAILED, vm.state.value.error)
        assertTrue("new-session" in vm.state.value.pendingDraftIds)
        store.failDraftSave = false
        vm.updateDraft("new-session", "随后编辑"); advanceUntilIdle()
        assertEquals(setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING), store.sessionDraft("new-session").localSources)
    }

    @Test fun `send consumption failure keeps sources and blocks stale snapshot until a durable edit`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.createSession { vm.onVisibleSessionChanged(it) }; advanceUntilIdle()
        vm.updateRecordingDraft("new-session", "voice"); advanceUntilIdle()
        val sent = vm.state.value.draftSnapshots.getValue("new-session")
        store.beforeDraftConsume = { error("synthetic consume failure") }
        vm.consumeDraft("new-session", sent.text, sent.revision); advanceUntilIdle()
        assertEquals(sent, store.sessionDraft("new-session"))
        assertTrue("new-session" in vm.state.value.pendingDraftIds)
        store.beforeDraftConsume = {}
        vm.updateDraft("new-session", "edited voice"); advanceUntilIdle()
        assertEquals(sent.localSources, vm.state.value.draftSnapshots.getValue("new-session").localSources)
        assertFalse("new-session" in vm.state.value.pendingDraftIds)
    }

    @Test fun `old send revision cannot consume same text retyped as recording`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.createSession { vm.onVisibleSessionChanged(it) }; advanceUntilIdle()
        vm.updateDraft("new-session", "same"); advanceUntilIdle()
        val sent = vm.state.value.draftSnapshots.getValue("new-session")
        vm.updateDraft("new-session", "")
        vm.updateRecordingDraft("new-session", "same")
        vm.consumeDraft("new-session", sent.text, sent.revision)
        advanceUntilIdle()
        assertEquals("same", store.sessionDraft("new-session").text)
        assertEquals(setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING), store.sessionDraft("new-session").localSources)
        assertTrue(store.sessionDraft("new-session").revision != sent.revision)
    }

    @Test fun `successful consumption clears only sent sources before next keyboard draft`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.createSession { vm.onVisibleSessionChanged(it) }; advanceUntilIdle()
        vm.updateRecordingDraft("new-session", "sent"); advanceUntilIdle()
        val sent = vm.state.value.draftSnapshots.getValue("new-session")
        vm.consumeDraft("new-session", sent.text, sent.revision)
        vm.updateDraft("new-session", "next")
        advanceUntilIdle()
        assertEquals("next", store.sessionDraft("new-session").text)
        assertTrue(store.sessionDraft("new-session").localSources.isEmpty())
        assertFalse(store.sessionsFlow.value.single().temporary)
    }

    @Test fun `restoration cannot overwrite an edit queued before metadata finishes loading`() = runTest(dispatcher) {
        val session = dev.aiharness.core.data.db.SessionEntity("s", null, "合成", null, createdAt = 0, updatedAt = 0, draftText = "听写")
        val store = FakeChatStore(listOf(session), emptyList(), emptyList())
        store.draftSnapshots["s"] = dev.aiharness.core.session.SessionDraft("听写", setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING), "r")
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.updateDraft("s", "混合编辑")
        advanceUntilIdle()
        assertEquals("混合编辑", vm.state.value.drafts["s"])
        assertEquals(setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING), vm.state.value.draftSnapshots.getValue("s").localSources)
    }

    @Test fun `dictation appends to latest exact revision and remains one unsent draft`() = runTest(dispatcher) {
        val fixture = dev.aiharness.core.data.db.SessionEntity("s", null, "合成", null,
            createdAt = 0, updatedAt = 0, temporary = true, draftText = "original")
        val store = FakeChatStore(listOf(fixture), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.onVisibleSessionChanged("s")
        val results = mutableListOf<RecordingDraftResult>()
        fun add(revision: String) = vm.appendRecordingDraft("s", "  synthetic final  ", revision, { true }, results::add)
        add("") // Not restored yet.
        advanceUntilIdle()
        val first = vm.state.value.draftSnapshots.getValue("s")
        vm.updateDraftFromHost("s", "typed while dictating  ", setOf(dev.aiharness.core.engine.LocalContentSource.MAIL))
        add(first.revision) // Pending write.
        assertFalse(vm.isCurrentSendDraft("s", first))
        advanceUntilIdle()
        add(first.revision) // Stale revision after the edit settled.
        val base = vm.state.value.draftSnapshots.getValue("s")
        add(base.revision)
        add(base.revision) // Double tap must not append twice.
        assertFalse(vm.isCurrentSendDraft("s", base))
        assertEquals(base.text, vm.state.value.drafts["s"])
        advanceUntilIdle()
        val saved = store.sessionDraft("s")
        assertEquals("typed while dictating  \nsynthetic final", saved.text)
        assertEquals(base.localSources + dev.aiharness.core.engine.LocalContentSource.RECORDING, saved.localSources)
        assertTrue(vm.isCurrentSendDraft("s", saved))
        assertFalse(vm.isCurrentSendDraft("s", base))
        assertEquals(listOf(RecordingDraftResult.CONFLICT, RecordingDraftResult.CONFLICT,
            RecordingDraftResult.CONFLICT, RecordingDraftResult.CONFLICT, RecordingDraftResult.SAVED), results)
        vm.consumeDraft("s", base.text, base.revision) // An old send cannot consume the append.
        advanceUntilIdle()
        assertEquals(saved, store.sessionDraft("s"))
        assertTrue(store.sessionsFlow.value.single().temporary)
    }

    @Test fun `streaming review appends complete batch once with RECORDING and exact revision`() = runTest(dispatcher) {
        val session = SessionEntity("s", null, "合成", null, createdAt = 0, updatedAt = 0, draftText = "typed")
        val store = FakeChatStore(listOf(session), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.onVisibleSessionChanged("s")
        advanceUntilIdle()
        val initial = store.sessionDraft("s")
        val unusedSystem = object : SpeechInputEngine {
            override fun start(): SpeechInputEngine.Capture = error("must not fall back to system recognition")
        }
        val inputs = ChatDictationSource(unusedSystem, streamingSource = ChatStreamingDictationSource { isCurrentPage ->
            assertTrue(isCurrentPage())
            object : ChatStreamingDictationSource.Capture {
                override val events = flowOf(Event.SessionDraft("temporary only"), Event.Completed(listOf(
                    SpeechInputEvent.Final(0, "第一句", LOCAL_QWEN), SpeechInputEvent.Final(1, "第二句", LOCAL_QWEN),
                )))
                override suspend fun stop() = Unit
                override suspend fun cancel() = Unit
            }
        }) { error("streaming owns microphone reservation") }
        val controller = ChatDictationController(inputs, backgroundScope)
        controller.selectStreaming()
        controller.start(LOCAL_STREAMING)
        runCurrent()
        assertTrue(controller.state.value.canAdd)
        assertEquals(initial, store.sessionDraft("s"))

        vm.updateDraft("s", "typed while recording")
        advanceUntilIdle()
        fun append(revision: String) = controller.addToDraft { text, current, done ->
            vm.appendRecordingDraft("s", text, revision, current, done)
        }
        append(initial.revision)
        assertEquals(RecordingDraftResult.CONFLICT, controller.state.value.draftResult)
        val ready = store.sessionDraft("s")
        append(ready.revision)
        append(ready.revision)
        advanceUntilIdle()
        assertEquals("typed while recording\n第一句\n第二句", store.sessionDraft("s").text)
        assertEquals(setOf(RECORDING), store.sessionDraft("s").localSources)
        assertEquals(ChatDictationState(), controller.state.value)
    }

    @Test fun `navigation invalidates a queued dictation append even when returning to the same session`() = runTest(dispatcher) {
        val session = dev.aiharness.core.data.db.SessionEntity("a", null, "合成 A", null,
            createdAt = 0, updatedAt = 0, draftText = "A")
        val store = FakeChatStore(listOf(session, session.copy(id = "b", draftText = "B")), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.onVisibleSessionChanged("a")
        advanceUntilIdle()
        val results = mutableListOf<RecordingDraftResult>()
        val base = vm.state.value.draftSnapshots.getValue("a")
        vm.appendRecordingDraft("b", "stale route", "", { true }, results::add)
        vm.appendRecordingDraft("a", "stale screen", base.revision, { false }, results::add)
        vm.appendRecordingDraft("a", "not yet saved", base.revision, { true }, results::add)
        vm.onVisibleSessionChanged("b")
        vm.onVisibleSessionChanged("a")
        advanceUntilIdle()
        assertEquals(listOf(RecordingDraftResult.CONFLICT, RecordingDraftResult.CONFLICT, RecordingDraftResult.CONFLICT), results)
        assertEquals(base, store.sessionDraft("a"))
        assertEquals("B", store.sessionDraft("b").text)
        assertTrue(vm.state.value.pendingDraftIds.isEmpty())
    }

    @Test fun `failed append restores original and retry after a persisted conflict uses refreshed draft`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val vm = SessionsViewModel(store, FakeLocalChatModelSource())
        vm.createSession("original") { vm.onVisibleSessionChanged(it) }
        advanceUntilIdle()
        val id = "new-session"
        val results = mutableListOf<RecordingDraftResult>()
        fun add() = vm.appendRecordingDraft(id, "synthetic final", vm.state.value.draftSnapshots.getValue(id).revision,
            { true }, results::add)
        val base = store.sessionDraft(id)
        store.failDraftSave = true
        add()
        advanceUntilIdle()
        assertEquals(base, store.sessionDraft(id))
        assertTrue(vm.isCurrentSendDraft(id, base))
        store.failDraftSave = false
        val externalEdit = base.copy(text = "another edit", revision = "external revision")
        store.saveSessionDraft(id, externalEdit)
        add()
        advanceUntilIdle()
        assertEquals(externalEdit, store.sessionDraft(id))
        assertTrue(vm.isCurrentSendDraft(id, externalEdit))
        add()
        advanceUntilIdle()
        assertEquals(listOf(RecordingDraftResult.FAILED, RecordingDraftResult.CONFLICT, RecordingDraftResult.SAVED), results)
        assertEquals("another edit\nsynthetic final", store.sessionDraft(id).text)
        assertTrue(store.sessionDraft(id).localSources.contains(dev.aiharness.core.engine.LocalContentSource.RECORDING))
    }

    @Test fun `snapshot send gate fails closed even on empty attachment input but legacy callers still work`() {
        val voice = dev.aiharness.core.session.SessionDraft("final", setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING), "rev")
        assertFalse(draftAllowsSend(true, true, "final", null))
        assertFalse(draftAllowsSend(true, true, "", null))
        assertFalse(draftAllowsSend(true, true, "updated", voice))
        assertFalse(draftAllowsSend(false, true, "final", voice))
        assertTrue(draftAllowsSend(true, true, "final", voice))
        assertTrue(draftAllowsSend(true, false, "legacy", null))
    }

    @Test fun `homepage model selection includes local and is copied into new session`() = runTest(dispatcher) {
        val store = FakeChatStore(emptyList(), emptyList(), emptyList())
        val local = FakeLocalChatModelSource(listOf(LocalChatModel("model.gguf", "本机模型")))
        val vm = SessionsViewModel(store, local)
        advanceUntilIdle()
        vm.selectModel("local:model.gguf")
        vm.createSession(initialDraft = "首页首条消息") { }
        advanceUntilIdle()
        assertEquals("local:model.gguf", store.sessionsFlow.value.single().modelRef)
        assertEquals("首页首条消息", store.sessionsFlow.value.single().draftText)
        local.modelsFlow.value = emptyList()
        advanceUntilIdle()
        assertEquals(null, vm.state.value.selectedModelId)
    }

}
