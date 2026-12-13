package dev.aiharness.core.data.archive

/** Non-waiting, process-local admission. Reserve before publishing optimistic state or queuing work.
 * Acquire this before recorder commands, meeting projection and Room; never wait with its monitor held.
 */
object SessionWriteBarrier {
    class Busy : IllegalStateException("会话仍有任务、附件或保存操作；请处理完后重试")

    private val writers = mutableMapOf<String, Int>()
    private val exclusive = mutableSetOf<String>()
    private val generations = mutableSetOf<String>()

    /** One history/turn producer per session, while inbox and other ordinary writers still work. */
    @Synchronized fun tryGeneration(id: String): AutoCloseable? {
        val writer = tryWrite(id) ?: return null
        if (!generations.add(id)) {
            writer.close()
            return null
        }
        return lease {
            generations.remove(id)
            writer.close()
        }
    }

    @Synchronized fun tryWrite(id: String): AutoCloseable? {
        if (id in exclusive) return null
        writers[id] = writers.getOrDefault(id, 0) + 1
        return lease {
            val remaining = writers.getValue(id) - 1
            if (remaining == 0) writers.remove(id) else writers[id] = remaining
        }
    }

    @Synchronized fun exclusive(id: String): AutoCloseable {
        if (id in writers || !exclusive.add(id)) throw Busy()
        return lease { exclusive.remove(id) }
    }

    private fun lease(release: () -> Unit): AutoCloseable {
        var closed = false
        return AutoCloseable {
            synchronized(this) {
                if (!closed) {
                    closed = true
                    release()
                }
            }
        }
    }
}
