package dev.aiharness.core.data.session

import androidx.room.withTransaction
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.EventEntity
import dev.aiharness.core.session.EventStore
import dev.aiharness.core.session.LoggedEvent
import dev.aiharness.core.session.RewrittenTurn
import dev.aiharness.core.session.SessionEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Room 支撑的 append-only 事件库（计划书 §3.4，DSH「模型可见⟺已落库」）。
 *
 * EventStore 是同步接口（AgentLoop 在 Flow 里直接 append），而 Room DAO 是 suspend；
 * 这里用 runBlocking(Dispatchers.IO) 桥接。**调用方必须保证 append/events 不在主线程调用**
 * ——聊天层在 Dispatchers.IO 上跑 AgentLoop，因此满足该前提。
 *
 * seq 在事务内 max+1 分配；events 按 seq 升序返回；未知事件类型由 codec 返回 null 后跳过。
 * 本类不提供 update/delete 通道（append-only 仍是 API 级铁律）。
 */
class RoomEventStore(
    private val db: AiHarnessDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) : EventStore {

    override fun append(sessionId: String, event: SessionEvent): LoggedEvent = persist(sessionId, event, markUsed = false)

    override fun appendUserInput(sessionId: String, event: SessionEvent): LoggedEvent {
        require(event is SessionEvent.UserMessage || event is SessionEvent.InboxPut)
        return persist(sessionId, event, markUsed = true)
    }

    override fun appendRewrittenTurn(sessionId: String, turn: RewrittenTurn): LoggedEvent {
        val batch = persist(sessionId, turn.markUsed, turn::eventsAfter)
        return batch[batch.lastIndex - 1]
    }

    private fun persist(sessionId: String, event: SessionEvent, markUsed: Boolean): LoggedEvent =
        persist(sessionId, markUsed) { listOf(event) }.single()

    private fun persist(sessionId: String, markUsed: Boolean, eventsAfter: (Long) -> List<SessionEvent>): List<LoggedEvent> {
        val at = clock()
        return runBlocking(Dispatchers.IO) {
            db.withTransaction {
                val lastSeq = db.eventDao().maxSeq(sessionId)
                val batch = eventsAfter(lastSeq.toLong()).mapIndexed { index, event ->
                    val seq = lastSeq + index + 1
                    val encoded = SessionEventCodec.encode(event)
                    db.eventDao().insert(EventEntity(sessionId = sessionId, seq = seq, type = encoded.type,
                        payloadJson = encoded.payloadJson, createdAt = at))
                    LoggedEvent(seq.toLong(), at, sessionId, event)
                }
                if (markUsed) db.sessionDao().markUsed(sessionId, at)
                batch
            }
        }
    }

    override fun events(sessionId: String): List<LoggedEvent> = runBlocking(Dispatchers.IO) {
        db.eventDao().list(sessionId).mapNotNull { entity ->
            val event = SessionEventCodec.decode(entity.type, entity.payloadJson) ?: return@mapNotNull null
            LoggedEvent(
                seq = entity.seq.toLong(),
                timestamp = entity.createdAt,
                sessionId = entity.sessionId,
                event = event,
            )
        }
    }
}
