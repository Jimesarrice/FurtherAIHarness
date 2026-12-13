package dev.aiharness.feature.workspace

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

class MeetingTimestampMapTest {
    private val first = "[00:00:01–00:00:02] Speaker: same words"
    private val second = "[00:00:01–00:00:03] Speaker: same words"

    @Test fun `only exact range or unique start resolves to the exact block ordinal`() {
        val map = MeetingTimestampMap(listOf(first, "\n", "[00:00:05–00:00:08] Speaker: same words"))
        val line = "- Item；**原音频时间戳：** `[00:00:05–00:00:08]`"
        val result = assertNotNull(map.resolve(line))
        assertEquals(2, result.block)
        assertEquals("`[00:00:05–00:00:08]`", line.substring(result.range))
        assertEquals(0, map.resolve("原音频时间戳：00:00:01")?.block)
        assertNull(map.resolve("原音频时间戳：00:00:05–00:00:07"))
        assertNull(map.resolve("截止时间：00:00:05"))
        assertNull(map.resolve("原音频时间戳：00:00:05；备注：推断"))
        assertNull(map.resolve("原音频时间戳：未记录"))
    }

    @Test fun `ambiguous start repeated ranges and embedded lines do not alias playable rows`() {
        val map = MeetingTimestampMap(listOf(first, "\n", second, "\n", "plain text\n$first"))
        assertNull(map.resolve("原音频时间戳：00:00:01"))
        assertNull(map.resolve("原音频时间戳：[00:00:01–00:00:02]"))
        assertEquals(2, map.resolve("原音频时间戳：[00:00:01–00:00:03]")?.block)
        assertNull(MeetingTimestampMap(listOf("preface\n$first")).resolve("原音频时间戳：00:00:01"))
    }

    @Test fun `localized decimal display is recognized without normalizing an invented citation`() {
        val map = MeetingTimestampMap(listOf("[٠٠:٠٠:٠١–٠٠:٠٠:٠٢] Speaker: words"))
        assertEquals(0, map.resolve("原音频时间戳：٠٠:٠٠:٠١")?.block)
        assertNull(map.resolve("原音频时间戳：00:00:01"))
    }
}
