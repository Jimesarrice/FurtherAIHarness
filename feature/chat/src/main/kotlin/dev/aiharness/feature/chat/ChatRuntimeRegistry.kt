package dev.aiharness.feature.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.agent.DeepSeekChatTools
import dev.aiharness.agent.HostTools
import dev.aiharness.core.session.EventStore
import dev.aiharness.core.session.TaskItemStatus
import dev.aiharness.core.ui.effects.GlowEngine
import dev.aiharness.core.ui.effects.GlowPhase
import dev.aiharness.core.ui.effects.GlowState
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ChatRunEnd(val outcome: Outcome, val finishedAtNanos: Long) {
    enum class Outcome { COMPLETE, INCOMPLETE, ERROR, CANCELLED, NO_REPLY }
}

data class ChatTaskProgress(val completed: Int, val total: Int, val currentItem: String?)

data class ChatActivity(
    val title: String,
    val running: Boolean,
    val awaitingApproval: Boolean,
    val engine: GlowEngine? = null,
    val phase: GlowPhase? = null,
    val error: Long = 0,
    val runCount: Long = 0,
    val lastRunEnd: ChatRunEnd? = null,
    val taskProgress: ChatTaskProgress? = null,
) {
    fun glowState(): GlowState? {
        if (!running || engine == null || phase == null) return null
        return GlowState(engine, if (awaitingApproval) GlowPhase.AWAITING_APPROVAL else phase)
    }
}

/** Process owner, independent of every navigation entry. Each session has its own job and engine. */
@Singleton
class ChatRuntimeRegistry @Inject constructor(
    private val store:ChatStore,
    private val engines:ChatEngineFactory,
    private val localModels:LocalChatModelSource,
    private val deepSeek:DeepSeekChatTools,
    private val tools:ChatToolRegistryFactory,
    private val events:EventStore,
    @ChatIoDispatcher private val io:CoroutineDispatcher,
    private val host:HostTools,
    private val localContentAudit:LocalContentAudit? = null,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context? = null,
){
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val sessions=mutableMapOf<String,ChatViewModel>()
    private val observers=mutableMapOf<String,Job>()
    private val mutableActivity=MutableStateFlow<Map<String,ChatActivity>>(emptyMap())
    val activity:StateFlow<Map<String,ChatActivity>> = mutableActivity.asStateFlow()

    init{scope.launch{store.observeSessions().collect{rows->
        val deleted=sessions.filter{(id,runtime)->runtime.state.value.session!=null && rows.none{it.id==id}}.keys.toList()
        deleted.forEach{release(it)}
    }}}

    @Synchronized fun get(sessionId:String):ChatViewModel = sessions.getOrPut(sessionId){
        ChatViewModel(SavedStateHandle(mapOf("sessionId" to sessionId)), store, engines, localModels, deepSeek,
            tools, events, io, host, localContentAudit, appContext).also { runtime ->
            observers[sessionId]=scope.launch{runtime.state.collect{state->
                val title = state.session?.title ?: "对话"
                val awaitingApproval = state.approval != null
                val activeTasks = state.taskList?.snapshot
                    ?.takeIf { state.running && it.turnId == state.liveTaskListTurn }?.items
                val taskProgress = activeTasks?.let { items ->
                    ChatTaskProgress(
                        completed = items.count { it.status == TaskItemStatus.COMPLETED },
                        total = items.size,
                        currentItem = items.firstOrNull { it.status == TaskItemStatus.IN_PROGRESS }?.text,
                    )
                }
                val previous = mutableActivity.value[sessionId]
                val hostChanged = previous == null || previous.title != title ||
                    previous.running != state.running || previous.awaitingApproval != awaitingApproval
                if (previous == null || hostChanged || previous.engine != state.glowEngine ||
                    previous.phase != state.glowPhase || previous.error != state.runErrorCount ||
                    previous.runCount != state.runCount || previous.lastRunEnd != state.lastRunEnd ||
                    previous.taskProgress != taskProgress
                ) {
                    val activity = ChatActivity(
                        title, state.running, awaitingApproval, state.glowEngine, state.glowPhase,
                        error = state.runErrorCount,
                        runCount = state.runCount,
                        lastRunEnd = state.lastRunEnd,
                        taskProgress = taskProgress,
                    )
                    mutableActivity.update { it + (sessionId to activity) }
                    if (hostChanged) host.sessionActivity(sessionId,activity.title,activity.running,activity.awaitingApproval)
                }
            }}
        }
    }
    suspend fun deleteWhenIdle(sessionId: String, action: suspend () -> Unit) = removeWhenIdle(sessionId, action)

    /** Session admission -> recorder commands -> meeting projection -> Room writer. */
    suspend fun <T> removeWhenIdle(sessionId: String, action: suspend () -> T): T =
        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
            dev.aiharness.core.data.archive.SessionWriteBarrier.exclusive(sessionId).use {
                val runtime = synchronized(this@ChatRuntimeRegistry) { sessions[sessionId] }
                runtime?.beginDeletion()
                try {
                    val result = action()
                    synchronized(this@ChatRuntimeRegistry) { release(sessionId) }
                    result
                } finally {
                    runtime?.endDeletion()
                }
            }
        }

    @Synchronized fun stopAll(){sessions.values.forEach{it.stop()}}
    @Synchronized fun release(sessionId:String){
        sessions.remove(sessionId)?.disposeRuntime()
        observers.remove(sessionId)?.cancel()
        mutableActivity.update{it-sessionId}
        host.sessionActivity(sessionId,"",false,false)
    }
}

/** Navigation owns only this facade. Removing a page never disposes its process-owned runtime. */
@HiltViewModel
class ChatRouteViewModel @Inject constructor(state:SavedStateHandle,registry:ChatRuntimeRegistry):ViewModel(){
    val runtime=registry.get(state.get<String>("sessionId").orEmpty())
}

@HiltViewModel
class ChatTasksViewModel @Inject constructor(val registry:ChatRuntimeRegistry):ViewModel(){val activity=registry.activity}
