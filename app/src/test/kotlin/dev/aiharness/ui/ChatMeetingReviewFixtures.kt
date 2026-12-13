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
import dev.aiharness.core.data.db.MeetingReviewRow
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.feature.workspace.ManualMeetingActionReviews
import dev.aiharness.feature.workspace.MeetingActionConfiguration
import dev.aiharness.feature.workspace.MeetingActionConfigurationSource
import dev.aiharness.feature.workspace.MeetingActionEngineFactory
import dev.aiharness.feature.workspace.StreamingMeetingActionExtractor
import dev.aiharness.navigation.Destination
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow

internal const val REVIEW_FIXTURE_ID = "meeting-explicit-choice"
internal const val REVIEW_DECOY_ID = "meeting-current-chat"
internal const val REVIEW_TRANSCRIPT = "Plan on Friday.\r\nSecond line 😀"
internal const val REVIEW_PROPOSAL = "Check the synthetic plan"

internal fun reviewSnapshot(text: String, id: String = REVIEW_FIXTURE_ID) =
    MeetingTranscriptSnapshot.capture(MeetingView(id, "Synthetic title", text, "Not input"))

internal class FakeReviewReader : ChatMeetingReader {
    val reads = mutableListOf<String>()
    val watches = mutableListOf<String>()
    var listCalls = 0
    var rows = listOf(MeetingReviewRow(REVIEW_DECOY_ID, "Other synthetic meeting", 2),
        MeetingReviewRow(REVIEW_FIXTURE_ID, "Selected synthetic meeting", 1))
    val exact = MutableStateFlow<MeetingTranscriptSnapshot?>(reviewSnapshot(REVIEW_TRANSCRIPT))
    var listResult: suspend () -> List<MeetingReviewRow> = { rows }
    var readResult: suspend () -> MeetingTranscriptSnapshot? = { exact.value }
    override suspend fun list(): List<MeetingReviewRow> { listCalls++; return listResult() }
    override suspend fun readExact(id: String): MeetingTranscriptSnapshot? {
        reads += id
        return if (id == REVIEW_FIXTURE_ID) readResult() else null
    }
    override fun observeExact(id: String): Flow<MeetingTranscriptSnapshot?> {
        watches += id
        check(id == REVIEW_FIXTURE_ID)
        return exact
    }
}

/** Real MT3 extractor and parser with entirely synthetic configuration and no HTTP engine. */
internal class FakeReviewExtraction {
    val requests = mutableListOf<GenerateRequest>()
    var created = 0
    var configReads = 0
    var config = config()
    var beforeReadConfig: suspend (Int) -> Unit = {}
    var beforeRespond: suspend () -> Unit = {}
    var response = response(reviewSnapshot(REVIEW_TRANSCRIPT))
    val reviews = ManualMeetingActionReviews(StreamingMeetingActionExtractor(
        MeetingActionConfigurationSource { beforeReadConfig(++configReads); config },
        MeetingActionEngineFactory { configAtInvocation ->
            check(configAtInvocation === config)
            created++
            object : CompletionEngine {
                override val id = "offline-fake-only"
                override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow {
                    requests += request
                    beforeRespond()
                    emit(StreamChunk.TextDelta(0, response))
                    emit(StreamChunk.Finish(FinishReason.STOP))
                }
                override suspend fun stop() = Unit
            }
        },
    ))

    fun config(model: String = "fake-extraction-model", endpoint: String = "https://synthetic.invalid:8111/only/v1", key: String = "fake-key") =
        MeetingActionConfiguration(ModelEntity("model", "provider", model, "Presentation label", addedAt = 0),
            ProviderEntity("provider", "Synthetic review provider", "openai", endpoint, "ref", createdAt = 0), key)

    private fun response(snapshot: MeetingTranscriptSnapshot) = """
        {"version":1,"source":{"meetingId":"${snapshot.source.meetingId}","transcriptSha256":"${snapshot.source.transcriptSha256}"},"candidates":[{"kind":"todo","title":"$REVIEW_PROPOSAL","assigneeText":null,"timeText":"Friday","uncertainties":[],"evidence":[{"startUtf16":0,"endUtf16":4,"quote":"Plan"}]}]}
    """.trimIndent()
}

internal class ChatReviewNavFixture {
    class Host : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
    private val navHost = Host()
    val host = Host()
    private val models = ViewModelStore()
    private val navigator = ComposeNavigator()
    private val detachers = mutableListOf<() -> Unit>()
    val nav = NavHostController(ApplicationProvider.getApplicationContext<Application>()).apply {
        setLifecycleOwner(navHost)
        setViewModelStore(models)
        navigatorProvider.addNavigator(navigator)
        graph = createGraph(startDestination = Destination.SESSIONS.route) {
            composable(Destination.SESSIONS.route) {}
            composable(Destination.CHAT.route, listOf(navArgument("sessionId") { type = NavType.StringType })) {}
        }
    }

    init {
        navHost.lifecycle.currentState = Lifecycle.State.RESUMED
        host.lifecycle.currentState = Lifecycle.State.RESUMED
        navigate("current-chat")
    }

    fun navigate(sessionId: String) {
        val old = requireNotNull(nav.currentBackStackEntry)
        nav.navigate("chat/$sessionId")
        complete(old, requireNotNull(nav.currentBackStackEntry))
    }

    fun pop() {
        val old = requireNotNull(nav.currentBackStackEntry)
        check(nav.popBackStack())
        complete(old, requireNotNull(nav.currentBackStackEntry))
    }

    fun bind(scope: CoroutineScope, reader: ChatMeetingReader, extraction: FakeReviewExtraction) =
        ChatMeetingReviewPage(nav, requireNotNull(nav.currentBackStackEntry), host.lifecycle, scope, reader, extraction.reviews)
            .also { detachers += it.attach() }

    private fun complete(vararg entries: NavBackStackEntry) = entries.forEach(navigator::onTransitionComplete)

    fun close() {
        detachers.asReversed().forEach { it() }
        host.lifecycle.currentState = Lifecycle.State.DESTROYED
        navHost.lifecycle.currentState = Lifecycle.State.DESTROYED
        models.clear()
    }
}
