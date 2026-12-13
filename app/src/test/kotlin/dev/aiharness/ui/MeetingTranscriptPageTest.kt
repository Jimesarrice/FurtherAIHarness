package dev.aiharness.ui

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.navigation.navArgument
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.feature.workspace.MeetingPlaybackPage
import dev.aiharness.feature.workspace.MeetingPlaybackSource
import dev.aiharness.feature.workspace.MeetingPlaybackState
import dev.aiharness.feature.workspace.MeetingTranscriptSource
import kotlinx.coroutines.flow.MutableStateFlow
import dev.aiharness.navigation.Destination
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class MeetingTranscriptPageTest {
    @Test fun `wrong entry or meeting cannot read and same route reopen gets a fresh activation`() = runTest {
        withFixture { fixture ->
            val reply = CompletableDeferred<List<String>?>()
            val source = MeetingTranscriptSource { id, expected ->
                assertEquals(MEETING_ID, id)
                assertEquals(TRANSCRIPT, expected)
                reply.await()
            }
            val entry = assertNotNull(fixture.nav.currentBackStackEntry)
            val page = fixture.bind(source)
            val original = assertNotNull(page.source)
            assertNull(original.read("wrong-meeting", TRANSCRIPT))
            val oldRead = async(start = CoroutineStart.UNDISPATCHED) { original.read(MEETING_ID, TRANSCRIPT) }

            // Same destination and same meeting argument, but two distinct entries in the stack.
            fixture.nav.navigate("meeting/$MEETING_ID")
            val otherEntry = assertNotNull(fixture.nav.currentBackStackEntry)
            assertNotSame(entry, otherEntry)
            fixture.completeTransitions(entry, otherEntry)
            assertNull(page.source)
            assertNull(original.read(MEETING_ID, TRANSCRIPT))
            val other = assertNotNull(fixture.bind(source).source)
            fixture.nav.popBackStack()
            fixture.completeTransitions(otherEntry, entry)
            val reopened = assertNotNull(page.source)
            assertNotSame(original, reopened)
            assertNotSame(other, reopened)

            reply.complete(BLOCKS)
            assertNull(oldRead.await())
            assertNull(other.read(MEETING_ID, TRANSCRIPT))
            assertEquals(BLOCKS, reopened.read(MEETING_ID, TRANSCRIPT))
        }
    }

    @Test fun `stop resume navigation and disposal retire pending and published activations`() = runTest {
        withFixture { fixture ->
            val reply = CompletableDeferred<List<String>?>()
            var reads = 0
            val page = fixture.bind(MeetingTranscriptSource { _, _ -> reads++; reply.await() })
            val first = assertNotNull(page.source)
            val stopped = async(start = CoroutineStart.UNDISPATCHED) { first.read(MEETING_ID, TRANSCRIPT) }
            fixture.host.lifecycle.currentState = Lifecycle.State.CREATED
            assertNull(page.source)
            fixture.host.lifecycle.currentState = Lifecycle.State.RESUMED
            val resumed = assertNotNull(page.source)
            assertNotSame(first, resumed)
            reply.complete(BLOCKS)
            assertNull(stopped.await())
            assertEquals(BLOCKS, resumed.read(MEETING_ID, TRANSCRIPT))

            val entry = assertNotNull(fixture.nav.currentBackStackEntry)
            fixture.nav.navigate(Destination.WORKSPACE.route)
            val workspace = assertNotNull(fixture.nav.currentBackStackEntry)
            fixture.completeTransitions(entry, workspace)
            assertNull(page.source)
            assertNull(resumed.read(MEETING_ID, TRANSCRIPT))
            fixture.nav.popBackStack()
            fixture.completeTransitions(workspace, entry)
            val afterWorkspace = assertNotNull(page.source)
            fixture.detachLast()
            assertNull(page.source)
            assertNull(afterWorkspace.read(MEETING_ID, TRANSCRIPT))
            assertEquals(2, reads)
        }
    }

    @Test fun `background and a distinct entry close playback and retire late openings`() = runTest {
        withFixture { fixture ->
            var reply = CompletableDeferred<MeetingPlaybackPage?>()
            val source = object : MeetingTranscriptSource, MeetingPlaybackSource {
                override suspend fun read(meetingId: String, expectedTranscript: String) = BLOCKS
                override suspend fun openPlayback(meetingId: String, transcript: String) = reply.await()
            }
            val binding = fixture.bind(source)
            val first = binding.source as MeetingPlaybackSource
            val pending = async(start = CoroutineStart.UNDISPATCHED) { first.openPlayback(MEETING_ID, TRANSCRIPT) }
            fixture.host.lifecycle.currentState = Lifecycle.State.STARTED
            val late = Playback()
            reply.complete(late)
            assertNull(pending.await())
            assertEquals(1, late.releases)
            fixture.host.lifecycle.currentState = Lifecycle.State.RESUMED
            val current = Playback()
            reply = CompletableDeferred<MeetingPlaybackPage?>(current)
            val resumed = binding.source as MeetingPlaybackSource
            assertNotSame(first, resumed)
            assertEquals(current, resumed.openPlayback(MEETING_ID, TRANSCRIPT))
            fixture.host.lifecycle.currentState = Lifecycle.State.CREATED
            assertEquals(1, current.releases)
            assertNull(binding.source)

            fixture.host.lifecycle.currentState = Lifecycle.State.RESUMED
            val active = binding.source as MeetingPlaybackSource
            val navigating = Playback()
            reply = CompletableDeferred<MeetingPlaybackPage?>(navigating)
            assertEquals(navigating, active.openPlayback(MEETING_ID, TRANSCRIPT))
            val entry = assertNotNull(fixture.nav.currentBackStackEntry)
            fixture.nav.navigate("meeting/$MEETING_ID")
            fixture.completeTransitions(entry, assertNotNull(fixture.nav.currentBackStackEntry))
            assertEquals(1, navigating.releases)
            assertNull(active.openPlayback(MEETING_ID, TRANSCRIPT))
        }
    }

    private class Playback : MeetingPlaybackPage {
        override val state = MutableStateFlow(MeetingPlaybackState())
        override val blocks = BLOCKS
        override val playableBlocks = setOf(0)
        var releases = 0
        override suspend fun playBlock(index: Int) = Unit
        override fun toggle() = Unit
        override fun seek(positionMs: Int) = Unit
        override fun skip(deltaMs: Int) = Unit
        override fun close() { releases++ }
    }

    private suspend fun withFixture(test: suspend (Fixture) -> Unit) {
        val fixture = Fixture()
        try { test(fixture) } finally { fixture.close() }
    }

    private class Host : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    private class Fixture {
        val host = Host()
        private val models = ViewModelStore()
        private val navigator = ComposeNavigator()
        private val detachers = mutableListOf<() -> Unit>()
        val nav = NavHostController(ApplicationProvider.getApplicationContext<Application>()).apply {
            setLifecycleOwner(host)
            setViewModelStore(models)
            navigatorProvider.addNavigator(navigator)
            graph = createGraph(startDestination = Destination.WORKSPACE.route) {
                composable(Destination.WORKSPACE.route) {}
                composable(Destination.MEETING.route, listOf(navArgument("meetingId") { type = NavType.StringType })) {}
            }
        }

        init {
            host.lifecycle.currentState = Lifecycle.State.RESUMED
            val workspace = assertNotNull(nav.currentBackStackEntry)
            nav.navigate("meeting/$MEETING_ID")
            completeTransitions(workspace, assertNotNull(nav.currentBackStackEntry))
        }

        fun bind(source: MeetingTranscriptSource) = MeetingTranscriptPage(
            nav, assertNotNull(nav.currentBackStackEntry), host.lifecycle, source,
        ).also { detachers += it.attach() }

        fun completeTransitions(vararg entries: NavBackStackEntry) = entries.forEach(navigator::onTransitionComplete)
        fun detachLast() = detachers.removeAt(detachers.lastIndex).invoke()

        fun close() {
            detachers.asReversed().forEach { it() }
            host.lifecycle.currentState = Lifecycle.State.DESTROYED
            models.clear()
        }
    }

    private companion object {
        const val MEETING_ID = "meeting-mt9o"
        const val TRANSCRIPT = "one\ntwo"
        val BLOCKS = listOf("one", "\n", "two")
    }
}
