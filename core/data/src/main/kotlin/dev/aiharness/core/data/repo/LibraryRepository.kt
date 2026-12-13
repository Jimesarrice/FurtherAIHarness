package dev.aiharness.core.data.repo

import androidx.room.withTransaction
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.ChunkEntity
import dev.aiharness.core.data.db.LibraryItemEntity
import kotlinx.coroutines.flow.Flow
import java.util.UUID

data class LibraryImportResult(val itemId: String, val chunks: Int)

/**
 * 资料库导入与分块（B17a）。
 *
 * P0 只支持纯文本/Markdown：按空行分段，目标块 800 字符、重叠 100 字符；
 * 条目与全部分块在同一事务内落库，避免「有条目无块」。嵌入/PDF/DOCX 解析属后续。
 */
class LibraryRepository(
    private val db: AiHarnessDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun observeAll(): Flow<List<LibraryItemEntity>> = db.libraryDao().observeAll()

    suspend fun importText(
        title: String,
        content: String,
        type: String = "md",
        uri: String = "",
        chunkSize: Int = 800,
        overlap: Int = 100,
    ): LibraryImportResult {
        require(title.isNotBlank()) { "资料标题不能为空" }
        require(content.isNotBlank()) { "资料内容不能为空" }
        require(chunkSize in 200..4000) { "分块大小需在 200–4000" }
        require(overlap in 0 until chunkSize) { "重叠长度需小于分块大小" }

        val itemId = UUID.randomUUID().toString()
        val chunks = chunk(content, chunkSize, overlap)
        db.withTransaction {
            db.libraryDao().insert(
                LibraryItemEntity(
                    id = itemId,
                    type = type,
                    uri = uri,
                    title = title.trim(),
                    tagsJson = "[]",
                    createdAt = clock(),
                )
            )
            db.libraryDao().insertChunks(
                chunks.mapIndexed { index, text ->
                    ChunkEntity(
                        id = UUID.randomUUID().toString(),
                        itemId = itemId,
                        seq = index,
                        text = text,
                        embeddingBlob = null,
                        tokenCount = (text.length / 4).coerceAtLeast(1),
                    )
                }
            )
        }
        return LibraryImportResult(itemId, chunks.size)
    }

    suspend fun delete(itemId: String) {
        db.libraryDao().byId(itemId)?.let { db.libraryDao().delete(it) }
    }

    suspend fun chunkCount(itemId: String): Int = db.libraryDao().chunks(itemId).size

    /** 按空行优先切段，段内按窗口切；下一块从上一块末尾重叠 overlap 字符。 */
    internal fun chunk(content: String, chunkSize: Int, overlap: Int): List<String> {
        val normalized = content.replace("\r\n", "\n").trim()
        if (normalized.isEmpty()) return emptyList()
        val paragraphs = normalized.split(Regex("\n\\s*\n"))
        val chunks = ArrayList<String>()
        val current = StringBuilder()
        for (paragraph in paragraphs) {
            val text = paragraph.trim()
            if (text.isEmpty()) continue
            if (current.isNotEmpty() && current.length + text.length + 2 > chunkSize) {
                // 段落边界优先：整段成块，不跨段携带重叠（重叠只在超大段落内部使用）。
                chunks += current.toString()
                current.clear()
            }
            if (text.length > chunkSize) {
                // 超大段落：窗口切分，块间重叠。先清空 current，避免上一段的重叠前缀
                // 与新段落拼出一个几乎重复的短块。
                if (current.isNotBlank()) {
                    chunks += current.toString()
                    current.clear()
                }
                var start = 0
                while (start < text.length) {
                    val end = (start + chunkSize).coerceAtMost(text.length)
                    chunks += text.substring(start, end)
                    if (end == text.length) break
                    start = (end - overlap).coerceAtLeast(start + 1)
                }
            } else {
                if (current.isNotEmpty()) current.append("\n\n")
                current.append(text)
            }
        }
        if (current.isNotBlank()) chunks += current.toString()
        return chunks.filter { it.isNotBlank() }
    }
}
