package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.pow

/**
 * calculate 内置工具（计划书 §4.6 P0，R9）：表达式求值，**禁成员访问防沙箱逃逸**。
 *
 * 自研递归下降解析器，只允许：数字、+ - * / % ^、一元正负、括号、常量 pi/e。
 * 任何其它标识符/成员访问（如 `foo.bar`、`System.exit`）一律解析失败 → 错误结果回喂。
 * 只读 + 并发安全。错误（除零/非法表达式）包装为 ToolResult(isError) 不抛出。
 */
object CalculateTool {

    val definition: ToolDefinition = ToolDefinition(
        schema = ToolSchema(
            name = "calculate",
            description = "Evaluate a mathematical expression. Supports + - * / % ^, parentheses, and constants pi/e. No variables or member access.",
            parametersJson = """{"type":"object","properties":{"expression":{"type":"string","description":"the math expression, e.g. 23 * 45"}},"required":["expression"]}""",
        ),
        isReadOnly = true,
        isConcurrencySafe = true,
        executor = ToolExecutor { args -> run(args) },
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun run(argumentsJson: String): ToolResult {
        val expression = try {
            json.parseToJsonElement(argumentsJson).jsonObject["expression"]?.jsonPrimitive?.content
        } catch (_: Exception) {
            null
        } ?: return ToolResult("计算失败：缺少 expression 参数", isError = true)
        return try {
            val value = ExpressionParser(expression).parse()
            ToolResult(formatNumber(value))
        } catch (e: Exception) {
            ToolResult("计算失败：${e.message ?: "非法表达式"}", isError = true)
        }
    }

    private fun formatNumber(v: Double): String =
        if (v == v.toLong().toDouble() && !v.isInfinite()) v.toLong().toString() else v.toString()

    /** 递归下降解析器（仅数学表达式，禁标识符/成员访问）。 */
    private class ExpressionParser(private val text: String) {
        private var pos = 0

        fun parse(): Double {
            val v = expression()
            skipWs()
            if (pos < text.length) throw IllegalArgumentException("意外字符 '${text[pos]}'（位置 $pos）")
            return v
        }

        private fun expression(): Double {
            var v = term()
            while (true) {
                skipWs()
                when (peek()) {
                    '+' -> { pos++; v += term() }
                    '-' -> { pos++; v -= term() }
                    else -> return v
                }
            }
        }

        private fun term(): Double {
            var v = factor()
            while (true) {
                skipWs()
                when (peek()) {
                    '*' -> { pos++; v *= factor() }
                    '/' -> { pos++; val d = factor(); if (d == 0.0) throw ArithmeticException("除以零"); v /= d }
                    '%' -> { pos++; val d = factor(); if (d == 0.0) throw ArithmeticException("模零"); v %= d }
                    else -> return v
                }
            }
        }

        private fun factor(): Double {
            val base = unary()
            skipWs()
            return if (peek() == '^') { pos++; base.pow(factor()) } else base // 右结合
        }

        private fun unary(): Double {
            skipWs()
            return when (peek()) {
                '-' -> { pos++; -unary() }
                '+' -> { pos++; unary() }
                else -> primary()
            }
        }

        private fun primary(): Double {
            skipWs()
            val c = peek() ?: throw IllegalArgumentException("表达式意外结束")
            if (c == '(') {
                pos++
                val v = expression()
                skipWs()
                if (peek() != ')') throw IllegalArgumentException("缺少右括号")
                pos++
                return v
            }
            if (c.isDigit() || c == '.') return number()
            // 仅允许常量 pi/e；其它标识符（含成员访问）一律拒绝
            if (text.startsWith("pi", pos)) { pos += 2; return Math.PI }
            if (c == 'e' && !text.startsWith("exp", pos)) { pos++; return Math.E }
            throw IllegalArgumentException("非法标识符或成员访问（位置 $pos）")
        }

        private fun number(): Double {
            val start = pos
            while (pos < text.length && (text[pos].isDigit() || text[pos] == '.')) pos++
            val s = text.substring(start, pos)
            return s.toDoubleOrNull() ?: throw IllegalArgumentException("非法数字 '$s'")
        }

        private fun peek(): Char? = if (pos < text.length) text[pos] else null
        private fun skipWs() { while (pos < text.length && text[pos].isWhitespace()) pos++ }
    }
}