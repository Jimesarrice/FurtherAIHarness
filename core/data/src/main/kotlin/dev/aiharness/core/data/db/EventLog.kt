package dev.aiharness.core.data.db

import androidx.room.withTransaction

/**
 * 事件日志写入口：会话的唯一真相（计划书 §3.4）。
 *
 * seq 分配必须在事务内做（读 max → +1 → insert），否则并发追加会撞
 * (session_id, seq) 唯一索引。这里用 Room 的 withTransaction 把三步包成一个原子单元。
 *
 * 只追加，不改写：本类不提供任何 update/delete 通道。
 */
class EventLog(private val db: AiHarnessDatabase) {

    /**
     * 追加一条事件，返回自增主键。
     *
     * @param type 事件类型（user/message、assistant/step、tool/approval…）
     * @param payloadJson 已序列化的载荷；本层不解释其结构，投影层负责。
     */
    suspend fun append(
        sessionId: String,
        type: String,
        payloadJson: String,
        createdAt: Long,
    ): Long = db.withTransaction {
        val dao = db.eventDao()
        val next = dao.maxSeq(sessionId) + 1
        dao.insert(
            EventEntity(
                sessionId = sessionId,
                seq = next,
                type = type,
                payloadJson = payloadJson,
                createdAt = createdAt,
            )
        )
    }

    /** 批量追加（同一事务内连续分配 seq），用于恢复时补合成事件。 */
    suspend fun appendAll(
        sessionId: String,
        items: List<Triple<String, String, Long>>,
    ): List<Long> = db.withTransaction {
        val dao = db.eventDao()
        var seq = dao.maxSeq(sessionId)
        items.map { (type, payload, at) ->
            seq += 1
            dao.insert(
                EventEntity(
                    sessionId = sessionId,
                    seq = seq,
                    type = type,
                    payloadJson = payload,
                    createdAt = at,
                )
            )
        }
    }

    suspend fun history(sessionId: String): List<EventEntity> = db.eventDao().list(sessionId)
}