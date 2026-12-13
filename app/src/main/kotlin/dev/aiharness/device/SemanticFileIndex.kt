package dev.aiharness.device

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlin.math.sqrt

internal interface TextEmbedder {
    val dimensions: Int
    val modelKey: String
    suspend fun isReady(): Boolean
    suspend fun embed(texts: List<String>, query: Boolean = false): List<FloatArray>
}

internal data class SemanticChunk(val paragraph: Int, val part: Int, val text: String)

internal fun semanticChunks(body: String): List<SemanticChunk> = buildList {
    var paragraph = 0
    for (block in body.replace("\r\n", "\n").replace('\r', '\n').splitToSequence(Regex("\n[\\t ]*\n+"))) {
        val text = block.trim()
        if (text.isEmpty()) continue
        paragraph++
        var start = 0
        var part = 0
        while (start < text.length && size < 64) {
            var end = (start + 384).coerceAtMost(text.length)
            if (end < text.length && text[end].isLowSurrogate()) end--
            add(SemanticChunk(paragraph, ++part, text.substring(start, end)))
            start = end
        }
        if (size >= 64) break
    }
}

internal fun isSemanticDocument(path: String): Boolean {
    val parts = path.replace('\\', '/').lowercase().split('/')
    if (parts.any { it.startsWith('.') || it in setOf("mail", "mails", "email", "emails", "maildir", "mail-cache", "mail-attachments") }) return false
    return parts.last().substringAfterLast('.', "") !in setOf("eml", "emlx", "msg", "mbox", "pst", "ost", "db", "sqlite", "sqlite3")
}

internal fun <T> reciprocalRanks(vector: List<T>, lexical: List<T>): List<T> {
    val scores = linkedMapOf<T, Double>()
    for (ranking in listOf(vector, lexical)) ranking.distinct().forEachIndexed { rank, key ->
        scores[key] = scores.getOrDefault(key, 0.0) + 1.0 / (61 + rank)
    }
    return scores.entries.sortedByDescending { it.value }.map { it.key }
}

/** Separate SQLiteOpenHelper (no Room migration). Platform SQLite cannot load sqlite-vec.
 * The [vectorRanking] method is the seam for a future sqlite-vec-backed ranker. */
@Singleton
class SemanticFileIndex internal constructor(
    private val context: Context,
    private val source: LocalFileIndex,
    private val embedder: TextEmbedder,
) : SQLiteOpenHelper(context, DB_NAME, null, 1) {
    @Inject constructor(@ApplicationContext context: Context, source: LocalFileIndex, embedder: BgeEmbedder) :
        this(context, source, embedder as TextEmbedder)

    internal data class Status(val running: Boolean = false, val scanned: Int = 0, val total: Int = 0)
    internal sealed interface BuildResult {
        data object Busy : BuildResult
        data object ModelRequired : BuildResult
        data class Indexed(val chunks: Int, val scanned: Int, val total: Int) : BuildResult
    }
    private val _status = MutableStateFlow(Status())
    internal val status = _status.asStateFlow()
    private val operation = Mutex()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE indexed(path TEXT PRIMARY KEY, modified INTEGER NOT NULL, size INTEGER NOT NULL, model TEXT NOT NULL)")
        db.execSQL("CREATE TABLE chunks(id INTEGER PRIMARY KEY, path TEXT NOT NULL, paragraph INTEGER NOT NULL, part INTEGER NOT NULL, snippet TEXT NOT NULL, vector BLOB NOT NULL)")
        db.execSQL("CREATE INDEX chunks_path ON chunks(path)")
        db.execSQL("CREATE VIRTUAL TABLE lexical USING fts4(body)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    internal suspend fun ready() = withContext(Dispatchers.IO) { embedder.isReady() }
    internal suspend fun diskBytes() = withContext(Dispatchers.IO) {
        listOf("", "-wal", "-shm", "-journal").sumOf { context.getDatabasePath(DB_NAME + it).length() }
    }
    internal fun chunkCount(): Int = readableDatabase.rawQuery("SELECT count(*) FROM chunks", null).use { it.moveToFirst(); it.getInt(0) }

    internal suspend fun clear() = withContext(Dispatchers.IO) {
        operation.withLock {
            val db = writableDatabase
            db.transaction { delete("lexical", null, null); delete("chunks", null, null); delete("indexed", null, null) }
            db.execSQL("VACUUM")
            _status.value = Status()
        }
    }

    internal suspend fun build(fs: SafeFileSystem): BuildResult = withContext(Dispatchers.IO) {
        if (!operation.tryLock()) return@withContext BuildResult.Busy
        try {
            if (!embedder.isReady()) return@withContext BuildResult.ModelRequired
            val snapshot = source.semanticFiles().filter { isSemanticDocument(it.path) && it.isCurrent(fs) }
            _status.value = Status(true, 0, snapshot.size)
            val db = writableDatabase
            val wanted = snapshot.associateBy { it.path }
            val stored = mutableMapOf<String, IndexedFile>()
            db.rawQuery("SELECT path,modified,size,model FROM indexed", null).use { c ->
                while (c.moveToNext()) {
                    val entry = IndexedFile(c.getString(0), c.getLong(1), c.getLong(2))
                    if (entry == wanted[entry.path] && c.getString(3) == embedder.modelKey) stored[entry.path] = entry
                }
            }
            val stale = db.rawQuery("SELECT path FROM indexed", null).use { c ->
                buildList { while (c.moveToNext()) c.getString(0).let { if (it !in stored) add(it) } }
            }
            db.transaction { for (path in stale) { coroutineContext.ensureActive(); removeFile(path) } }
            var totalChunks = chunkCount()
            for ((i, file) in snapshot.withIndex()) {
                coroutineContext.ensureActive()
                if (totalChunks >= MAX_CHUNKS) break
                if (file.path !in stored) {
                    val body = source.semanticBody(file) ?: continue
                    val all = semanticChunks(body)
                    if (all.size > MAX_CHUNKS - totalChunks) break
                    val vectors = all.chunked(8).flatMap { batch -> embedder.embed(batch.map { it.text }) }
                    check(vectors.size == all.size)
                    val encoded = vectors.map { encodeVector(it, embedder.dimensions) }
                    coroutineContext.ensureActive()
                    if (!file.isCurrent(fs)) continue
                    db.transaction {
                        execSQL("INSERT INTO indexed VALUES(?,?,?,?)", arrayOf(file.path, file.modified, file.size, embedder.modelKey))
                        all.zip(encoded).forEach { (chunk, vector) ->
                            val id = compileStatement("INSERT INTO chunks(path,paragraph,part,snippet,vector) VALUES(?,?,?,?,?)").use {
                                it.bindString(1, file.path); it.bindLong(2, chunk.paragraph.toLong()); it.bindLong(3, chunk.part.toLong())
                                it.bindString(4, chunk.text); it.bindBlob(5, vector); it.executeInsert()
                            }
                            execSQL("INSERT INTO lexical(docid,body) VALUES(?,?)", arrayOf(id, chunk.text))
                        }
                    }
                    totalChunks += all.size
                }
                _status.value = Status(true, i + 1, snapshot.size)
            }
            BuildResult.Indexed(totalChunks, _status.value.scanned, snapshot.size)
        } finally {
            _status.value = _status.value.copy(running = false)
            operation.unlock()
        }
    }

    internal fun definition(fs: SafeFileSystem) = ToolDefinition(
        ToolSchema("semantic_search", "混合语义与全文检索本机文件，返回路径、段落与片段；引用请用 [n]。",
            """{"type":"object","properties":{"query":{"type":"string","maxLength":200},"top_k":{"type":"integer","minimum":1,"maximum":20,"default":5}},"required":["query"],"additionalProperties":false}"""),
        isReadOnly = true,
        // Result-driven provenance: don't race this read against outbound tool calls.
        isConcurrencySafe = false,
        approvalLevel = { 0 },
        executor = ToolExecutor { raw ->
            val args = ToolArguments.objectOrNull(raw)
            val query = (args?.get("query") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            if (query.isNullOrEmpty() || query.length > 200) ToolResult("query 应为 1–200 字符。", isError = true)
            else search(fs, query, ((args["top_k"] as? JsonPrimitive)?.intOrNull ?: 5).coerceIn(1, 20))
        },
    )

    private suspend fun search(fs: SafeFileSystem, query: String, topK: Int): ToolResult = withContext(Dispatchers.IO) {
        if (!operation.tryLock()) return@withContext ToolResult("语义索引正在更新，请稍后重试。", isError = true)
        try {
            if (!embedder.isReady()) return@withContext ToolResult(MODEL_REQUIRED, isError = true)
            val db = readableDatabase
            val eligible = db.rawQuery("SELECT path,modified,size FROM indexed WHERE model=?", arrayOf(embedder.modelKey)).use { c ->
                buildSet {
                    while (c.moveToNext()) {
                        coroutineContext.ensureActive()
                        val file = IndexedFile(c.getString(0), c.getLong(1), c.getLong(2))
                        if (isSemanticDocument(file.path) && file.isCurrent(fs)) add(file.path)
                    }
                }
            }
            if (eligible.isEmpty() || chunkCount() == 0) return@withContext ToolResult("语义索引未就绪：请先构建全文索引，再到设置 → 存储构建语义索引。", isError = true)
            val vector = unitVector(embedder.embed(listOf(query), query = true).single(), embedder.dimensions)
            val vectors = vectorRanking(db, vector, eligible)
            val lexical = lexicalRanking(db, query, eligible)
            val rows = reciprocalRanks(vectors, lexical).take(topK).mapNotNull { id ->
                db.rawQuery("SELECT path,paragraph,part,snippet FROM chunks WHERE id=?", arrayOf(id.toString())).use { c ->
                    if (c.moveToFirst()) SemanticHit(c.getString(0), c.getInt(1), c.getInt(2), c.getString(3)) else null
                }
            }
            renderSemanticHits(rows)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ToolResult("语义检索失败：请检查模型是否完整，或在设置 → 存储重新构建索引。", isError = true)
        } finally {
            operation.unlock()
        }
    }

    private suspend fun vectorRanking(db: SQLiteDatabase, query: FloatArray, eligible: Set<String>): List<Long> =
        db.rawQuery("SELECT id,path,vector FROM chunks ORDER BY id LIMIT $MAX_CHUNKS", null).use { c ->
            val scores = ArrayList<Pair<Long, Double>>()
            while (c.moveToNext()) {
                coroutineContext.ensureActive()
                if (c.getString(1) !in eligible) continue
                val bytes = c.getBlob(2)
                if (bytes.size != query.size * 4) continue
                val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                var score = 0.0
                for (weight in query) score += weight.toDouble() * floats.get()
                if (score.isFinite() && score > 0) scores += c.getLong(0) to score
            }
            scores.sortedByDescending { it.second }.take(CANDIDATES).map { it.first }
        }

    private fun lexicalRanking(db: SQLiteDatabase, query: String, eligible: Set<String>): List<Long> {
        val terms = query.split(Regex("\\s+")).filter(String::isNotBlank).take(12)
        val match = terms.joinToString(" AND ") { term ->
            val suffix = if (term.matches(Regex("[a-zA-Z0-9]+"))) "*" else ""
            "\"${term.replace("\"", "\"\"")}$suffix\""
        }
        val scores = linkedMapOf<Long, Double>()
        if (terms.any { it.any(Char::isLetterOrDigit) }) {
            db.rawQuery("SELECT docid,path,matchinfo(lexical,'x') FROM lexical JOIN chunks ON id=docid WHERE lexical MATCH ? LIMIT $MAX_CHUNKS", arrayOf(match)).use { c ->
                while (c.moveToNext()) {
                    if (c.getString(1) !in eligible) continue
                    val stats = ByteBuffer.wrap(c.getBlob(2)).order(ByteOrder.nativeOrder()).asIntBuffer()
                    var score = 0.0
                    while (stats.remaining() >= 3) {
                        val hits = stats.get(); val corpusHits = stats.get(); stats.get()
                        score += hits.toDouble() / corpusHits.coerceAtLeast(1)
                    }
                    scores[c.getLong(0)] = score
                }
            }
        }
        // FTS4 does not segment Han substrings. Retain the local full-text index's literal fallback.
        val where = terms.joinToString(" AND ") { "instr(lower(snippet),lower(?)) > 0" }
        db.rawQuery("SELECT id,path FROM chunks WHERE $where ORDER BY id LIMIT $MAX_CHUNKS", terms.toTypedArray()).use { c ->
            while (c.moveToNext()) if (c.getString(1) in eligible) scores.putIfAbsent(c.getLong(0), 0.0)
        }
        return scores.entries.sortedByDescending { it.value }.take(CANDIDATES).map { it.key }
    }

    private fun SQLiteDatabase.removeFile(path: String) {
        execSQL("DELETE FROM lexical WHERE docid IN (SELECT id FROM chunks WHERE path=?)", arrayOf(path))
        delete("chunks", "path=?", arrayOf(path))
        delete("indexed", "path=?", arrayOf(path))
    }

    private inline fun SQLiteDatabase.transaction(block: SQLiteDatabase.() -> Unit) {
        beginTransaction()
        try { block(); setTransactionSuccessful() } finally { endTransaction() }
    }

    private companion object {
        const val DB_NAME = "semantic-index.db"
        const val MAX_CHUNKS = 6000
        const val CANDIDATES = 80
        const val MODEL_REQUIRED = "语义模型未就绪：请在设置 → 存储下载并校验 BGE 模型。"
    }
}

internal data class IndexedFile(val path: String, val modified: Long, val size: Long) {
    fun isCurrent(fs: SafeFileSystem): Boolean = runCatching {
        val file = fs.resolve(path)
        file == File(path) && file.isFile && file.canRead() && file.lastModified() == modified && file.length() == size
    }.getOrDefault(false)
}

internal data class SemanticHit(val path: String, val paragraph: Int, val part: Int, val text: String)

internal fun renderSemanticHits(hits: List<SemanticHit>): ToolResult {
    if (hits.isEmpty()) return ToolResult("未找到相关片段。")
    val text = StringBuilder("本机语义检索结果（引用请使用 [n]）：\n")
    val sources = linkedSetOf<LocalContentSource>()
    val truncation = "\n（结果过多，已截断）"
    for ((index, hit) in hits.withIndex()) {
        val block = "\n[${index + 1}] ${hit.path} · 段落 ${hit.paragraph}（片 ${hit.part}）\n${hit.text}\n"
        if (text.length + block.length > 6000 - truncation.length) { text.append(truncation); break }
        text.append(block)
        if (LocalContentSource.isRecordingReference(hit.path)) sources += LocalContentSource.RECORDING
    }
    return ToolResult(text.toString(), localSources = sources)
}

private fun unitVector(vector: FloatArray, dimensions: Int): FloatArray {
    check(vector.size == dimensions)
    val norm = sqrt(vector.sumOf { it.toDouble() * it })
    check(norm.isFinite() && norm > 0)
    return FloatArray(dimensions) { (vector[it] / norm).toFloat() }
}

private fun encodeVector(vector: FloatArray, dimensions: Int): ByteArray =
    ByteBuffer.allocate(dimensions * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
        asFloatBuffer().put(unitVector(vector, dimensions))
    }.array()
