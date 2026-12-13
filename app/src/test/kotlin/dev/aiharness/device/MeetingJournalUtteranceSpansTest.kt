package dev.aiharness.device

import dev.aiharness.device.MeetingJournalUtteranceSpans.Span
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

class MeetingJournalUtteranceSpansTest {
    @Test fun `matches the recorder format and preserves multiline whitespace in original order`() {
        val utterances = listOf(
            MeetingUtterance(1_002, 2_250, "  Speaker A", "  first\r\n  second\n"),
            MeetingUtterance(0, 80, "Speaker B ", "\nlast  \t"),
            MeetingUtterance(85, 99, "", ""),
        )
        val originalLocale = Locale.getDefault(Locale.Category.FORMAT)
        try {
            for (locale in listOf(Locale.US, Locale.forLanguageTag("ar-EG"))) {
                Locale.setDefault(Locale.Category.FORMAT, locale)
                val render = assertNotNull(MeetingJournalUtteranceSpans.render(KEY, START, END, utterances))
                val formatted = utterances.map { recorderFormat(START, it) }
                assertEquals(formatted.joinToString("\n"), render.text)
                val spans = assertNotNull(render.candidate.verify(KEY, END, render.text))
                var start = 0
                for ((ordinal, expected) in formatted.withIndex()) {
                    val end = start + expected.length
                    assertEquals(Span(ordinal, start, end), spans[ordinal])
                    assertEquals(expected, render.text.substring(start, end))
                    if (ordinal != formatted.lastIndex) assertEquals('\n', render.text[end])
                    start = end + 1
                }
                assertEquals(formatted.size, spans.size)
            }
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, originalLocale)
        }
    }

    @Test fun `identical rendered utterances and timestamps retain distinct original ordinals`() {
        val first = MeetingUtterance(200, 320, "Speaker", "duplicate")
        val second = first.copy(startMs = 10, endMs = 30)
        val line = recorderFormat(START, first)
        assertEquals(line, recorderFormat(START, second))
        val render = assertNotNull(MeetingJournalUtteranceSpans.render(KEY, START, END, listOf(first, second, first)))
        assertEquals(listOf(line, line, line).joinToString("\n"), render.text)
        assertEquals(List(3) { ordinal ->
            val start = ordinal * (line.length + 1)
            Span(ordinal, start, start + line.length)
        }, render.candidate.verify(KEY, END, render.text))
    }

    @Test fun `span ends use UTF-16 units and keep supplementary characters intact`() {
        val first = UTTERANCE.copy(speaker = "🙂", text = "note\n🚀")
        val render = assertNotNull(MeetingJournalUtteranceSpans.render(KEY, START, END, listOf(first, first)))
        val line = recorderFormat(START, first)
        assertEquals(line.length - 2, line.codePointCount(0, line.length))
        val (a, b) = assertNotNull(render.candidate.verify(KEY, END, render.text))
        assertEquals(Span(0, 0, line.length), a)
        assertEquals(Span(1, line.length + 1, render.text.length), b)
        assertEquals("🚀", render.text.substring(a.endExclusive - 2, a.endExclusive))
        assertNull(render.candidate.verify(KEY, END, render.text.removeRange(a.endExclusive - 1, a.endExclusive)))
    }

    @Test fun `only the exact record identity and text verify`() {
        val utterances = listOf(UTTERANCE.copy(text = "café\r\nsecond "), UTTERANCE)
        val render = assertNotNull(MeetingJournalUtteranceSpans.render(KEY, START, END, utterances))
        val candidate = render.candidate
        val text = render.text
        assertNotNull(candidate.verify(KEY, END, text))
        assertNull(candidate.verify(KEY.replace("-1.wav", "-2.wav"), END, text))
        assertNull(candidate.verify(KEY, END + 1, text))
        assertNull(candidate.verify(KEY, END, text.replace("second", "Second")))
        assertNull(candidate.verify(KEY, END, text.replace("é", "é")))
        assertNull(candidate.verify(KEY, END, text.replace("\r\n", "\n")))
        assertNull(candidate.verify(KEY, END, text.dropLast(1)))
        assertNull(candidate.verify(KEY, END, text.replaceRange(text.lastIndexOf('\n'), text.lastIndexOf('\n') + 1, " ")))
    }

    @Test fun `malformed Unicode cannot be accepted through replacement`() {
        val render = assertNotNull(MeetingJournalUtteranceSpans.render(KEY, START, END, listOf(UTTERANCE.copy(text = "?"))))
        for (malformed in listOf("\uD800", "\uDC00", "\uD800\uD800")) {
            assertNull(MeetingJournalUtteranceSpans.render(KEY, START, END, listOf(UTTERANCE.copy(speaker = malformed))))
            assertNull(MeetingJournalUtteranceSpans.render(KEY, START, END, listOf(UTTERANCE.copy(text = malformed))))
            assertNull(MeetingJournalUtteranceSpans.render(malformed, START, END, listOf(UTTERANCE)))
            assertNull(render.candidate.verify(KEY, END, render.text.dropLast(1) + malformed))
            assertNull(render.candidate.verify(malformed, END, render.text))
        }
    }

    @Test fun `rejects invalid elapsed ranges and prevents overflow`() {
        val valid = listOf(UTTERANCE)
        assertNull(MeetingJournalUtteranceSpans.render(KEY, -1, END, valid))
        assertNull(MeetingJournalUtteranceSpans.render(KEY, START, START, valid))
        assertNull(MeetingJournalUtteranceSpans.render(KEY, START, START + 10_001, valid))
        assertNull(MeetingJournalUtteranceSpans.render(KEY, Long.MAX_VALUE - 5, Long.MIN_VALUE, valid))
        for (invalid in listOf(UTTERANCE.copy(startMs = -1), UTTERANCE.copy(startMs = UTTERANCE.endMs),
            UTTERANCE.copy(endMs = -1), UTTERANCE.copy(endMs = END - START + 1), UTTERANCE.copy(endMs = Long.MAX_VALUE),
        )) assertNull(MeetingJournalUtteranceSpans.render(KEY, START, END, listOf(UTTERANCE, invalid)))

        val nearLimit = Long.MAX_VALUE - 5
        val key = "pending-$nearLimit-1.wav"
        val last = UTTERANCE.copy(startMs = 4, endMs = 5)
        val render = assertNotNull(MeetingJournalUtteranceSpans.render(key, nearLimit, Long.MAX_VALUE, listOf(last)))
        assertEquals(recorderFormat(nearLimit, last), render.text)
        assertNotNull(render.candidate.verify(key, Long.MAX_VALUE, render.text))
        assertNull(MeetingJournalUtteranceSpans.render(key, nearLimit, Long.MAX_VALUE, listOf(last.copy(endMs = 6))))
    }

    @Test fun `bounds candidate count key and total text`() {
        val render = assertNotNull(MeetingJournalUtteranceSpans.render(KEY, START, END, List(64) { UTTERANCE }))
        assertEquals(64, render.candidate.verify(KEY, END, render.text)?.size)
        assertNull(MeetingJournalUtteranceSpans.render(KEY, START, END, List(65) { UTTERANCE }))
        assertNull(MeetingJournalUtteranceSpans.render(KEY, START, END, emptyList()))
        for (invalidKey in listOf("", " ", "k".repeat(129))) {
            assertNull(MeetingJournalUtteranceSpans.render(invalidKey, START, END, listOf(UTTERANCE)))
            assertNull(render.candidate.verify(invalidKey, END, render.text))
        }
        assertNull(render.candidate.verify(KEY, 0, render.text))
        assertNull(render.candidate.verify(KEY, END, ""))

        val max = 64 * 1024
        val prefixLength = recorderFormat(START, UTTERANCE.copy(text = "")).length
        val full = UTTERANCE.copy(text = "x".repeat(max - prefixLength))
        val atLimit = assertNotNull(MeetingJournalUtteranceSpans.render(KEY, START, END, listOf(full)))
        assertEquals(max, atLimit.text.length)
        assertNotNull(atLimit.candidate.verify(KEY, END, atLimit.text))
        assertNull(atLimit.candidate.verify(KEY, END, atLimit.text + "x"))
        assertNull(MeetingJournalUtteranceSpans.render(KEY, START, END, listOf(full.copy(text = full.text + "x"))))
        assertNull(MeetingJournalUtteranceSpans.render(KEY, START, END, listOf(full, UTTERANCE)))
    }

    private fun recorderFormat(offset: Long, u: MeetingUtterance) =
        "[${MeetingRecorder.stamp(offset + u.startMs)}–${MeetingRecorder.stamp(offset + u.endMs)}] ${u.speaker}：${u.text}"

    private companion object {
        const val START = 3_661_000L
        const val END = START + 3_000
        const val KEY = "pending-00000003661000-1.wav"
        val UTTERANCE = MeetingUtterance(10, 30, "Speaker", "sample")
    }
}
