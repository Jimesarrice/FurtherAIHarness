package dev.aiharness.engine.cloud

import okio.BufferedSource

/**
 * 最小 SSE（Server-Sent Events）读取器。
 *
 * 按 WHATWG SSE 规范处理本项目用到的子集：
 * - `data:` 行累积 payload（前导单空格剥除）；多行 data 以 `\n` 连接；
 * - 空行 = 事件边界，派发累积 payload；
 * - `:` 开头 = 注释（keep-alive），忽略；
 * - `event:` / `id:` / `retry:` 本批忽略（OpenAI 兼容端点不用）；
 * - CRLF 与 LF 都接受（okio readUtf8Line 两者通吃）；
 * - EOF 时未派发的残留 payload 补派发（宽容非规范服务器）。
 *
 * [block] 返回 false 时立即停止读取（`[DONE]` 哨兵用）。
 * 取消：调用方 cancel OkHttp call 后 readUtf8Line 抛 IOException，自然中断。
 */
object SseReader {

    fun forEachData(source: BufferedSource, block: (String) -> Boolean) {
        val data = StringBuilder()
        var hasData = false
        while (true) {
            val line = source.readUtf8Line() ?: break
            when {
                line.isEmpty() -> {
                    if (hasData) {
                        val payload = data.toString()
                        data.setLength(0)
                        hasData = false
                        if (!block(payload)) return
                    }
                }
                line.startsWith(":") -> Unit
                line.startsWith("data:") -> {
                    var v = line.substring(5)
                    if (v.startsWith(" ")) v = v.substring(1)
                    if (hasData) data.append('\n')
                    data.append(v)
                    hasData = true
                }
                else -> Unit
            }
        }
        if (hasData) block(data.toString())
    }
}