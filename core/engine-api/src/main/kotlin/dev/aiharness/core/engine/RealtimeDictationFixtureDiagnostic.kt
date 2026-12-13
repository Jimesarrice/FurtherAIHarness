package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationFixtureSpeechInputEngine.AudioBatch
import dev.aiharness.core.engine.RealtimeDictationFixtureSpeechInputEngine.Observations
import dev.aiharness.core.engine.SpeechInputEvent.Completed
import dev.aiharness.core.engine.SpeechInputEvent.Final
import dev.aiharness.core.engine.SpeechInputEvent.Partial
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext

/**
 * Creates a fresh, cold capture of the fixed synthetic diagnostic script for offline integration.
 * It grants no authority to connect, record, or send anything and uses no real audio or transport.
 */
fun createRealtimeDictationFixtureCapture(): SpeechInputEngine.Capture = newDiagnosticCapture()

private fun newDiagnosticCapture() = RealtimeDictationFixtureSpeechInputEngine(
    created = """{"type":"session.created","session":{"id":"diagnostic"}}""",
    updated = """{"type":"session.updated","session":{"id":"diagnostic"}}""",
    batches = listOf(
        AudioBatch(
            pcm16le = byteArrayOf(0, 0),
            eventId = "diagnostic-append",
            responses = listOf(
                """{"type":"input_audio_buffer.committed","item_id":"diagnostic-item","previous_item_id":null}""",
                """{"type":"conversation.item.input_audio_transcription.text","item_id":"diagnostic-item","content_index":0,"text":"syn","stash":"thetic"}""",
                """{"type":"conversation.item.input_audio_transcription.text","item_id":"diagnostic-item","content_index":0,"text":"","stash":""}""",
                """{"type":"conversation.item.input_audio_transcription.completed","item_id":"diagnostic-item","content_index":0,"transcript":"fixture final"}""",
            ),
        ),
    ),
    finishResponses = listOf("""{"type":"session.finished"}"""),
).start()

/** Runs a fixed in-memory script for the App's Debug diagnostic; returns only pass/fail. */
suspend fun runRealtimeDictationFixtureDiagnostic(): Boolean {
    currentCoroutineContext().ensureActive()
    val passed = try {
        val capture = newDiagnosticCapture()
        val events = try {
            capture.events.toList()
        } finally {
            withContext(NonCancellable) { capture.cancel() }
        }
        // CLOUD is the fixture event's route label, not a live transport.
        events == listOf(Partial(0, "synthetic", CLOUD), Partial(0, "", CLOUD), Final(0, "fixture final", CLOUD), Completed) &&
            capture.observations == Observations(updates = 1, appends = 1, finishes = 1, closes = 1)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
    currentCoroutineContext().ensureActive()
    return passed
}
