package dev.aiharness.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * calculate 工具：安全表达式求值（白名单递归下降解析器，禁成员访问防沙箱逃逸），错误包装为结果回喂。
 * 注：CalculateTool 不是代码执行 eval，仅解析数学表达式（数字、加减乘除、幂、取模、括号、常量 pi 与 e），拒绝其它标识符。
 */
class CalculateToolTest {

    private fun calc(expr: String): ToolResult =
        CalculateTool.run("""{"expression":"$expr"}""")

    @Test
    fun arithmetic() {
        assertEquals("1035", calc("23 * 45").content)
        assertEquals("14", calc("2 + 3 * 4").content)
        assertEquals("20", calc("(2 + 3) * 4").content)
        assertEquals("1024", calc("2 ^ 10").content)
        assertEquals("2.5", calc("10 / 4").content)
        assertEquals("1", calc("10 % 3").content)
        assertEquals("-2", calc("-5 + 3").content)
    }

    @Test
    fun rightAssociativePower() {
        // 2^3^2 = 2^(3^2) = 2^9 = 512
        assertEquals("512", calc("2 ^ 3 ^ 2").content)
    }

    @Test
    fun constants() {
        assertTrue(calc("pi").content.startsWith("3.14159"))
        assertTrue(calc("e").content.startsWith("2.71828"))
        assertEquals("6.283185307179586", calc("2 * pi").content)
    }

    @Test
    fun integerFormatNoDecimal() {
        assertEquals("1035", calc("23*45").content)
        assertTrue(!calc("23*45").content.contains("."))
    }

    @Test
    fun memberAccessRejected() {
        assertTrue(calc("System.exit(0)").isError)
        assertTrue(calc("foo.bar").isError)
        assertTrue(calc("Runtime.getRuntime()").isError)
    }

    @Test
    fun divisionByZeroIsError() {
        val r = calc("1 / 0")
        assertTrue(r.isError)
        assertTrue(r.content.contains("除以零"))
    }

    @Test
    fun invalidExpressionIsError() {
        assertTrue(calc("2 +").isError)
        assertTrue(calc("(2 + 3").isError)
        assertTrue(calc("abc").isError)
    }

    @Test
    fun missingExpressionIsError() {
        val r = CalculateTool.run("{}")
        assertTrue(r.isError)
        assertTrue(r.content.contains("expression"))
    }

    @Test
    fun malformedArgsIsError() {
        assertTrue(CalculateTool.run("not json").isError)
    }

    @Test
    fun definitionIsReadOnlyConcurrencySafe() {
        assertTrue(CalculateTool.definition.isReadOnly)
        assertTrue(CalculateTool.definition.isConcurrencySafe)
        assertEquals("calculate", CalculateTool.definition.name)
    }
}