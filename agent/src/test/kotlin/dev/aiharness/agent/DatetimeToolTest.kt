package dev.aiharness.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** datetime 工具：当前时间 / 时区换算，非法时区错误回喂。 */
class DatetimeToolTest {

    @Test
    fun defaultZoneIsoFormat() {
        val r = DatetimeTool.run("{}")
        assertTrue(!r.isError)
        // yyyy-MM-ddTHH:mm:ss + (Z 或 ±HH:MM) + (zone)；UTC 用 Z，其余用偏移
        assertTrue(Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(Z|[+\-]\d{2}:\d{2}) \(.+\)""").matches(r.content), r.content)
    }

    @Test
    fun utcZone() {
        val r = DatetimeTool.run("""{"timezone":"UTC"}""")
        assertTrue(!r.isError)
        assertTrue(r.content.contains("(UTC)"), r.content)
        // ISO-8601：UTC 偏移渲染为 Z（或 +00:00）
        assertTrue(r.content.contains("Z") || r.content.contains("+00:00"), r.content)
    }

    @Test
    fun shanghaiZone() {
        val r = DatetimeTool.run("""{"timezone":"Asia/Shanghai"}""")
        assertTrue(!r.isError)
        assertTrue(r.content.contains("(Asia/Shanghai)"), r.content)
        assertTrue(r.content.contains("+08:00"), r.content)
    }

    @Test
    fun invalidZoneIsError() {
        val r = DatetimeTool.run("""{"timezone":"Not/AZone"}""")
        assertTrue(r.isError)
        assertTrue(r.content.contains("非法时区"))
    }

    @Test
    fun definitionReadOnly() {
        assertTrue(DatetimeTool.definition.isReadOnly)
        assertTrue(DatetimeTool.definition.isConcurrencySafe)
        assertEquals("datetime", DatetimeTool.definition.name)
    }
}