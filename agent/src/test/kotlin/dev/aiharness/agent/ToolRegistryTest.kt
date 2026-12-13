package dev.aiharness.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 工具注册表：保序注册/查询/schema 导出。 */
class ToolRegistryTest {

    @Test
    fun registerGetAllSchemas() {
        val reg = ToolRegistry(listOf(CalculateTool.definition, DatetimeTool.definition))
        assertEquals("calculate", reg.get("calculate")?.name)
        assertEquals("datetime", reg.get("datetime")?.name)
        assertEquals(2, reg.all().size)
        assertEquals(listOf("calculate", "datetime"), reg.schemas().map { it.name })
    }

    @Test
    fun unknownReturnsNull() {
        assertNull(ToolRegistry().get("nope"))
    }

    @Test
    fun emptySchemas() {
        assertTrue(ToolRegistry().schemas().isEmpty())
        assertTrue(ToolRegistry().all().isEmpty())
    }

    @Test
    fun registerAdds() {
        val reg = ToolRegistry()
        reg.register(CalculateTool.definition)
        reg.register(DatetimeTool.definition)
        assertEquals(2, reg.all().size)
    }
}