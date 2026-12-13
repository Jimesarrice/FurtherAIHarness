package dev.aiharness.core.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process-wide activity for local synthesis, including overlapping requests. */
object LocalTtsActivity {
    private val lock = Any()
    private var requests = 0
    private val mutableActive = MutableStateFlow(false)
    val active = mutableActive.asStateFlow()

    suspend fun <T> duringSynthesis(block: suspend () -> T): T {
        synchronized(lock) { mutableActive.value = ++requests > 0 }
        return try {
            block()
        } finally {
            synchronized(lock) { mutableActive.value = --requests > 0 }
        }
    }
}
