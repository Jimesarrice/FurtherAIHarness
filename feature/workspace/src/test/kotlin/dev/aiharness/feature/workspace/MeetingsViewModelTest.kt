package dev.aiharness.feature.workspace

import dev.aiharness.core.workspace.InMemoryWorkspaceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MeetingsViewModelTest {

    private lateinit var store: InMemoryWorkspaceStore

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        store = InMemoryWorkspaceStore()
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `create meeting stores transcript and opens detail`() = runBlocking {
        val vm = MeetingsViewModel(store, FakeOnlineAudio())
        vm.startCreate()
        vm.updateTitle("周会")
        vm.updateTranscript("讨论了 B17 进度")
        var opened: String? = null
        vm.create { opened = it }

        val meeting = withTimeout(5_000) { vm.state.first { it.meetings.isNotEmpty() } }.meetings.single()
        assertEquals("周会", meeting.title)
        assertEquals(opened, meeting.id)
        assertEquals("讨论了 B17 进度", store.readMeeting(meeting.id)?.transcript)
    }

    @Test
    fun `blank title and blank transcript are rejected`() = runBlocking {
        val vm = MeetingsViewModel(store, FakeOnlineAudio())
        vm.startCreate()
        vm.create { error("不应创建") }
        assertEquals(MeetingError.TITLE_REQUIRED, vm.state.value.error)

        vm.updateTitle("周会")
        vm.create { error("不应创建") }
        assertEquals(MeetingError.TRANSCRIPT_REQUIRED, vm.state.value.error)
        assertTrue(vm.state.value.meetings.isEmpty())
    }

    @Test
    fun `online transcription appends text and derives title`() = runBlocking {
        val vm = MeetingsViewModel(store, FakeOnlineAudio(transcript = "在线转写内容"))
        vm.startCreate()
        vm.updateTranscript("已有内容")
        vm.transcribe(byteArrayOf(1), "meeting.m4a", "audio/m4a")
        val state = withTimeout(5_000) { vm.state.first { it.newTranscript.contains("在线转写内容") } }
        assertTrue(state.newTranscript.contains("已有内容"))
        assertEquals("meeting", state.newTitle)
        assertFalse(state.transcribing)
    }

    @Test
    fun `missing voice provider blocks transcription with clear error`() = runBlocking {
        val vm = MeetingsViewModel(store, FakeOnlineAudio(available = false))
        vm.startCreate()
        vm.transcribe(byteArrayOf(1), "meeting.m4a", "audio/m4a")
        val state = withTimeout(5_000) { vm.state.first { it.error != null } }
        assertEquals(MeetingError.AUDIO_UNAVAILABLE, state.error)
        assertTrue(state.newTranscript.isEmpty())
    }

    @Test
    fun `delete removes meeting`() = runBlocking {
        val meeting = store.createMeeting("周会", "转写")
        val vm = MeetingsViewModel(store, FakeOnlineAudio())
        withTimeout(5_000) { vm.state.first { it.meetings.size == 1 } }
        vm.delete(meeting.id)
        withTimeout(5_000) { vm.state.first { it.meetings.isEmpty() } }
        assertTrue(store.listMeetings().isEmpty())
    }
}

