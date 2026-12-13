package dev.aiharness.core.engine

import kotlinx.coroutines.sync.Mutex

/** Local chat and TTS share a finite native memory budget; cloud sessions remain independent. */
object LocalModelWork {
    val mutex=Mutex()
}
