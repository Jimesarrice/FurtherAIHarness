package dev.aiharness.device

import java.text.Normalizer
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** NFC-normalized Unicode code points. Whitespace and punctuation count; empty reference is undefined. */
internal fun ocrCer(reference: String, recognized: String): Double? {
    val ref = Normalizer.normalize(reference, Normalizer.Form.NFC).codePoints().toArray()
    if (ref.isEmpty()) return null
    val actual = Normalizer.normalize(recognized, Normalizer.Form.NFC).codePoints().toArray()
    val (rows, columns) = if (ref.size >= actual.size) ref to actual else actual to ref
    var previous = IntArray(columns.size + 1) { it }
    var current = IntArray(columns.size + 1)
    for (i in rows.indices) {
        current[0] = i + 1
        for (j in columns.indices) {
            current[j + 1] = minOf(previous[j + 1] + 1, current[j] + 1,
                previous[j] + if (rows[i] == columns[j]) 0 else 1)
        }
        val swap = previous; previous = current; current = swap
    }
    return previous.last().toDouble() / ref.size
}

internal data class OcrCerPage<T>(val id: String, val reference: String, val input: T)
internal data class OcrCerPageResult(
    val id: String, val route: String?, val elapsedMs: Long, val cer: Double?, val code: String?,
    val fallback: Boolean = false, val fallbackReason: String? = null,
)
internal data class OcrCerReport(val pages: List<OcrCerPageResult>) {
    // Macro mean of scoreable pages, not a character-weighted mean or a substitute for the failure count.
    val averageCer: Double? get() = pages.mapNotNull { it.cer }.takeIf { it.isNotEmpty() }?.average()
}

/** The caller supplies all pages and explicit engines. No data discovery, downloads or uploads. */
internal suspend fun <T> evaluateOcrCer(
    pages: List<OcrCerPage<T>>,
    engines: Map<String, suspend (T) -> OcrRecognition>,
    elapsedClockMs: () -> Long = TimeSource.Monotonic.markNow().let { start -> { start.elapsedNow().inWholeMilliseconds } },
): Map<String, OcrCerReport> = engines.mapValues { (_, recognize) ->
    OcrCerReport(pages.map { page ->
        currentCoroutineContext().ensureActive()
        val started = elapsedClockMs()
        val result = try {
            recognize(page.input)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return@map OcrCerPageResult(page.id, null, elapsedClockMs() - started, null,
                (e as? OcrEngineException)?.code ?: "OCR_EVALUATION_FAILED")
        }
        currentCoroutineContext().ensureActive()
        val elapsed = elapsedClockMs() - started
        val cer = if (result.truncated) null else ocrCer(page.reference, result.text)
        OcrCerPageResult(page.id, result.route, elapsed, cer, when {
            result.truncated -> "OCR_TRUNCATED"
            cer == null -> "OCR_EMPTY_REFERENCE"
            else -> null
        }, result.fallback, result.reasonCode)
    })
}
