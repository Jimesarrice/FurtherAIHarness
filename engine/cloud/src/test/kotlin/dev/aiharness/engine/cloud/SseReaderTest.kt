package dev.aiharness.engine.cloud

import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals

class SseReaderTest {

    private fun collect(sse: String): List<String> {
        val out = ArrayList<String>()
        SseReader.forEachData(Buffer().writeUtf8(sse)) { out.add(it); true }
        return out
    }

    @Test
    fun singleEvent() {
        assertEquals(listOf("""{"a":1}"""), collect("data: {\"a\":1}\n\n"))
    }

    @Test
    fun multiLineDataJoinedWithNewline() {
        assertEquals(listOf("line1\nline2"), collect("data: line1\ndata: line2\n\n"))
    }

    @Test
    fun crlfAccepted() {
        assertEquals(listOf("x", "y"), collect("data: x\r\n\r\ndata: y\r\n\r\n"))
    }

    @Test
    fun commentsAndOtherFieldsIgnored() {
        assertEquals(
            listOf("payload"),
            collect(": keep-alive\nevent: message\nid: 42\nretry: 1000\ndata: payload\n\n"),
        )
    }

    @Test
    fun leadingSingleSpaceStrippedOnlyOnce() {
        assertEquals(listOf(" x"), collect("data:  x\n\n"))
    }

    @Test
    fun emptyDataLineDispatchesEmptyString() {
        assertEquals(listOf(""), collect("data:\n\n"))
    }

    @Test
    fun doneSentinelStopsReading() {
        val out = ArrayList<String>()
        SseReader.forEachData(Buffer().writeUtf8("data: a\n\ndata: [DONE]\n\ndata: never\n\n")) {
            out.add(it)
            it != "[DONE]"
        }
        assertEquals(listOf("a", "[DONE]"), out)
    }

    @Test
    fun eofFlushesPendingPayload() {
        assertEquals(listOf("tail"), collect("data: tail"))
    }

    @Test
    fun emptyStreamYieldsNothing() {
        assertEquals(emptyList(), collect(""))
    }
}