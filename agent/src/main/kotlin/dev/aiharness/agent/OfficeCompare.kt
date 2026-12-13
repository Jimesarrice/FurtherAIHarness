package dev.aiharness.agent

/** Text view and line diff of Office files, used to show what an external editor changed. Formatting changes are not compared. */
object OfficeCompare {
    const val MAX_SIDE = 1000
    const val SHEET_RANGE = "A1:J1000"

    class Diff(val added: Int, val removed: Int, val text: String) {
        val changed get() = added + removed > 0
    }

    fun text(extension: String, bytes: ByteArray): String = when (extension.lowercase()) {
        "docx" -> DocxEditor.text(bytes)
        "pptx" -> PptxEditor.text(bytes)
        "xlsx" -> {
            val names = XlsxEditor.sheetNames(bytes)
            require(names.isNotEmpty()) { "不是 XLSX：没有工作表" }
            names.joinToString("\n") { name ->
                "--- 工作表 $name ---\n" + XlsxEditor.read(bytes, name, SHEET_RANGE).withIndex()
                    .filter { (_, row) -> row.any { it.isNotEmpty() } }
                    .joinToString("\n") { (i, row) -> "R${i + 1}: " + row.joinToString("\t").trimEnd('\t') }
            }
        }
        else -> throw IllegalArgumentException("仅支持 docx、xlsx、pptx")
    }

    /** Line diff after trimming the common head and tail; each side of the changed middle is capped at [MAX_SIDE] lines. */
    fun diff(before: String, after: String): Diff {
        val a = before.split("\n")
        val b = after.split("\n")
        var p = 0
        while (p < a.size && p < b.size && a[p] == b[p]) p++
        var s = 0
        while (s < a.size - p && s < b.size - p && a[a.size - 1 - s] == b[b.size - 1 - s]) s++
        val x = a.subList(p, a.size - s)
        val y = b.subList(p, b.size - s)
        if (x.isEmpty() && y.isEmpty()) return Diff(0, 0, "")
        if (x.size > MAX_SIDE || y.size > MAX_SIDE) return Diff(y.size, x.size, "改动过大（删除 ${x.size} 行，新增 ${y.size} 行），未逐行对比")
        val w = y.size + 1
        val t = IntArray((x.size + 1) * w)
        for (i in x.size - 1 downTo 0) for (j in y.size - 1 downTo 0) {
            t[i * w + j] = if (x[i] == y[j]) t[(i + 1) * w + j + 1] + 1 else maxOf(t[(i + 1) * w + j], t[i * w + j + 1])
        }
        val out = StringBuilder()
        var i = 0
        var j = 0
        var removed = 0
        var added = 0
        fun del(k: Int) {
            out.append("-L").append(p + k + 1).append(' ').append(x[k]).append('\n')
            removed++
        }
        fun ins(k: Int) {
            out.append("+L").append(p + k + 1).append(' ').append(y[k]).append('\n')
            added++
        }
        while (i < x.size && j < y.size) {
            when {
                x[i] == y[j] -> { i++; j++ }
                t[(i + 1) * w + j] >= t[i * w + j + 1] -> del(i++)
                else -> ins(j++)
            }
        }
        while (i < x.size) del(i++)
        while (j < y.size) ins(j++)
        return Diff(added, removed, out.toString().trimEnd())
    }
}
