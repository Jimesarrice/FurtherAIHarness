package dev.aiharness.core.session

/**
 * append-only 事件存储（计划书 §3.4，DSH「模型可见⟺已落库」铁律）。
 *
 * Room events 表持久化属 core-data 后续；本接口 + 内存实现供投影/恢复/单测。
 * append 只增不改不删；seq 全局单调递增；events 按落库序返回。
 */
interface EventStore {
    /** 追加事件并返回已落库形态（赋 seq/timestamp）。 */
    fun append(sessionId: String, event: SessionEvent): LoggedEvent

    /** Accept new user input (not replay/import). Persistent stores can record recency atomically. */
    fun appendUserInput(sessionId: String, event: SessionEvent): LoggedEvent {
        require(event is SessionEvent.UserMessage || event is SessionEvent.InboxPut)
        return append(sessionId, event)
    }

    /** Atomically replace a branch with its first durable input; return the committed TurnStart. */
    fun appendRewrittenTurn(sessionId: String, turn: RewrittenTurn): LoggedEvent =
        error("Atomic history rewrite is not supported by this event store")

    /** 按落库序返回会话全部事件（只读快照）。 */
    fun events(sessionId: String): List<LoggedEvent>
}

/** The rewind, retained-prefix repairs and replacement input become visible together. */
data class RewrittenTurn(
    val rewind: SessionEvent.HistoryRewind,
    val repairs: List<SessionEvent>,
    val summary: SessionEvent.CompactionSummary?,
    val selection: SessionEvent.ModelSelection,
    val start: SessionEvent.TurnStart,
    val input: SessionEvent.UserMessage,
    val markUsed: Boolean,
) {
    /** [lastSeq] is read inside the append transaction; ordinary writers may have advanced it. */
    fun eventsAfter(lastSeq: Long): List<SessionEvent> = buildList {
        add(rewind)
        addAll(repairs)
        summary?.let { add(it.copy(maskThroughSeq = lastSeq + size)) }
        add(selection)
        add(start)
        add(input)
    }
}

/** 内存实现（测试/桌面用；Android 侧由 core-data Room 实现替换）。clock 可注入以便测试。 */
class InMemoryEventStore(private val clock: () -> Long = System::currentTimeMillis) : EventStore {
    private val logs = HashMap<String, MutableList<LoggedEvent>>()
    private var nextSeq = 1L

    @Synchronized
    override fun append(sessionId: String, event: SessionEvent): LoggedEvent {
        val logged = LoggedEvent(nextSeq++, clock(), sessionId, event)
        logs.getOrPut(sessionId) { mutableListOf() }.add(logged)
        return logged
    }

    @Synchronized
    override fun appendRewrittenTurn(sessionId: String, turn: RewrittenTurn): LoggedEvent {
        val batch = turn.eventsAfter(nextSeq - 1).mapIndexed { index, event ->
            LoggedEvent(nextSeq + index, clock(), sessionId, event)
        }
        logs.getOrPut(sessionId) { mutableListOf() }.addAll(batch)
        nextSeq += batch.size
        return batch[batch.lastIndex - 1]
    }

    @Synchronized
    override fun events(sessionId: String): List<LoggedEvent> =
        logs[sessionId]?.toList() ?: emptyList()
}