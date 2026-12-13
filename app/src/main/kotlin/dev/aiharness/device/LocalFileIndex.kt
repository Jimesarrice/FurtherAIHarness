package dev.aiharness.device

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.LocalContentSource
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray

/** Local FTS index. Inaccessible subtrees never erase previously indexed rows. */
@Singleton
class LocalFileIndex @Inject constructor(@ApplicationContext context:Context):SQLiteOpenHelper(context,"file-index.db",null,2){
    override fun onCreate(db:SQLiteDatabase){
        db.execSQL("CREATE TABLE files(path TEXT PRIMARY KEY,modified INTEGER,size INTEGER)")
        db.execSQL("CREATE VIRTUAL TABLE content USING fts4(path,body)")
        createBuildLog(db)
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int){
        if(oldVersion<2)createBuildLog(db)
    }
    private fun createBuildLog(db:SQLiteDatabase){
        db.execSQL("CREATE TABLE index_build_log(category TEXT NOT NULL, reason TEXT NOT NULL, total INTEGER NOT NULL, samples TEXT NOT NULL, PRIMARY KEY(category,reason))")
    }
    private val busy=AtomicBoolean(false)
    private val _progress=MutableStateFlow("尚未开始")
    val progress:StateFlow<String> = _progress
    @Volatile private var lastRoot=""
    @Volatile private var lastComplete=false
    fun build(fs:SafeFileSystem,root:File,parser:LocalDocumentParser):String = buildWithParser(fs,root){parser.parse(it)}

    internal fun buildWithParser(fs:SafeFileSystem,root:File,parse:(File)->String):String {
        check(busy.compareAndSet(false,true)){"已有索引任务运行，请查看 index_status"}
        lastRoot="";lastComplete=false
        val skipped=ReasonCounts();val inaccessible=ReasonCounts();val excluded=ReasonCounts()
        fun reasons()="\nskipped_reasons=$skipped\ninaccessible_reasons=$inaccessible\nexcluded_reasons=$excluded"
        _progress.value="准备扫描${reasons()}"
        try{
            val canonicalRoot=fs.resolve(root.path);require(canonicalRoot.isDirectory){"索引源不是目录"}
            lastRoot=canonicalRoot.path;_progress.value="扫描中：$lastRoot${reasons()}"
            var updated=0;var unchanged=0;var truncated=0;var limited=false
            val seen=mutableSetOf<String>();val visited=mutableSetOf<String>();val protected=mutableListOf<File>()
            val queue=ArrayDeque<File>();queue.add(canonicalRoot)
            val db=writableDatabase
            while(queue.isNotEmpty()){
                val directory=queue.removeFirst()
                if(!visited.add(directory.path))continue
                try{
                    fs.resolve(directory.path)
                    Files.newDirectoryStream(directory.toPath()).use{entries->
                        for(entry in entries){
                            val attrs=try{
                                Files.readAttributes(entry,BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
                            }catch(e:Exception){
                                if(e !is IOException && e !is SecurityException)throw e
                                inaccessible.add("entry_unreadable",entry.toString());protected+=entry.toFile();continue
                            }
                            if(attrs.isSymbolicLink){excluded.add("symlink",entry.toString());continue}
                            val file=try{fs.resolve(entry.toString())}catch(_:IllegalArgumentException){excluded.add("path_policy",entry.toString());continue}
                            if(file.name.startsWith('.')){excluded.add("hidden",file.path);continue}
                            if(attrs.isDirectory){queue.add(file);continue}
                            if(!attrs.isRegularFile){excluded.add("not_regular",file.path);continue}
                            if(seen.size>=MAX_FILES){limited=true;break}
                            seen+=file.path
                            _progress.value="已扫描 ${seen.size} · 更新 $updated · 跳过 ${skipped.total} · 不可读 ${inaccessible.total} · 排除 ${excluded.total}${reasons()}"
                            val modified=file.lastModified();val size=file.length()
                            val same=db.rawQuery("SELECT 1 FROM files WHERE path=? AND modified=? AND size=?",arrayOf(file.path,modified.toString(),size.toString())).use{it.moveToFirst()}
                            if(same){unchanged++;continue}
                            val text=try{parse(file)}catch(e:Exception){
                                skipped.add(when(e){
                                    is DocumentNotIndexable -> e.reason
                                    is AccessDeniedException,is SecurityException,is FileNotFoundException -> "file_unreadable"
                                    else -> "parse_failed"
                                },file.path);continue
                            }
                            if(!file.isFile || file.lastModified()!=modified || file.length()!=size){skipped.add("changed_during_scan",file.path);continue}
                            if(text.isBlank()){skipped.add("no_text",file.path);continue}
                            db.beginTransaction()
                            try{
                                db.delete("content","path=?",arrayOf(file.path));db.delete("files","path=?",arrayOf(file.path))
                                db.execSQL("INSERT INTO content(path,body) VALUES(?,?)",arrayOf(file.path,text.take(MAX_BODY_CHARS)))
                                db.execSQL("INSERT INTO files(path,modified,size) VALUES(?,?,?)",arrayOf(file.path,modified,size))
                                db.setTransactionSuccessful();updated++;if(text.length>MAX_BODY_CHARS)truncated++
                            }finally{db.endTransaction()}
                        }
                    }
                }catch(e:Exception){
                    if(directory==canonicalRoot || (e !is IOException && e !is DirectoryIteratorException && e !is SecurityException && e !is IllegalArgumentException))throw e
                    inaccessible.add("directory_unreadable",directory.path);protected+=directory
                }
                if(limited)break
            }
            var removed=0
            if(!limited){
                val stale=mutableListOf<String>()
                db.rawQuery("SELECT path FROM files",null).use{cursor->while(cursor.moveToNext()){
                    val path=cursor.getString(0);val file=File(path)
                    if(SafeFileSystem.contains(canonicalRoot,file) && path !in seen && protected.none{SafeFileSystem.contains(it,file)}){
                        if(runCatching{fs.resolve(path);!file.exists()}.getOrDefault(false))stale+=path
                    }
                }}
                db.beginTransaction();try{stale.forEach{db.delete("content","path=?",arrayOf(it));db.delete("files","path=?",arrayOf(it))};db.setTransactionSuccessful();removed=stale.size}finally{db.endTransaction()}
            }
            saveBuildLog(db,listOf("skipped" to skipped,"inaccessible" to inaccessible,"excluded" to excluded))
            lastComplete=!limited && inaccessible.total==0
            val result="增量索引${if(lastComplete)"完成" else "部分完成"} scanned=${seen.size} updated=$updated unchanged=$unchanged skipped=${skipped.total} inaccessible=${inaccessible.total} excluded=${excluded.total} removed=$removed limited=$limited truncated=$truncated；纯本地，无上传${reasons()}"
            _progress.value=result;return result
        }catch(e:Exception){_progress.value="失败：${e.message}${reasons()}";throw e}finally{busy.set(false)}
    }
    private fun saveBuildLog(db: SQLiteDatabase, categories: List<Pair<String, ReasonCounts>>) {
        db.beginTransaction()
        try {
            db.delete("index_build_log", null, null)
            categories.forEach { (category, reasons) -> reasons.save(db, category) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun explain(reason: String?, limit: Int): String {
        val filter = reason?.trim()?.takeIf { it.isNotEmpty() }
        val sampleLimit = limit.coerceIn(1, MAX_REASON_SAMPLES)
        return readableDatabase.rawQuery(
            "SELECT category,reason,total,samples FROM index_build_log ORDER BY category,reason", null,
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use "尚无索引构建记录；首次使用或数据库升级后，请先运行 index_build。"
            val lines = StringBuilder()
            do {
                val category = cursor.getString(0)
                val entryReason = cursor.getString(1)
                val count = cursor.getInt(2)
                if (entryReason.isEmpty()) {
                    if (filter == null) lines.appendLine("$category=$count")
                } else if (filter == null || filter == entryReason) {
                    lines.appendLine("  $category/$entryReason=$count")
                    val paths = JSONArray(cursor.getString(3))
                    repeat(minOf(sampleLimit, paths.length())) { lines.appendLine("    ${paths.getString(it)}") }
                }
            } while (cursor.moveToNext())
            if (lines.isEmpty()) "最近一次索引构建没有该原因：$filter"
            else "最近一次索引构建：\n${lines.trimEnd()}"
        }
    }

    /** Bounded metadata snapshot; semantic indexing reuses parsed FTS text without opening source documents. */
    internal fun semanticFiles(): List<IndexedFile> = readableDatabase.rawQuery(
        "SELECT path,modified,size FROM files ORDER BY path LIMIT $MAX_FILES", null,
    ).use { c -> buildList { while (c.moveToNext()) add(IndexedFile(c.getString(0), c.getLong(1), c.getLong(2))) } }

    internal fun semanticBody(file: IndexedFile): String? = readableDatabase.rawQuery(
        "SELECT body FROM content JOIN files ON content.path=files.path WHERE files.path=? AND modified=? AND size=?",
        arrayOf(file.path, file.modified.toString(), file.size.toString()),
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    fun status():String=readableDatabase.rawQuery("SELECT COUNT(*) FROM files",null).use{it.moveToFirst();"indexed_files=${it.getLong(0)} local_only=true running=${busy.get()} complete=$lastComplete root=$lastRoot\n${_progress.value}\n可通过 index_explain 查看最近一次构建的原因与样例路径。"}
    fun search(fs:SafeFileSystem,query:String):String = searchToolResult(fs, query).content

    internal fun localPathClues(fs: SafeFileSystem, query: String): List<String> =
        searchHits(fs, query).keys.filterNot(LocalContentSource::isRecordingReference).take(5)

    internal fun searchToolResult(fs:SafeFileSystem,query:String):ToolResult {
        val results = searchHits(fs, query)
        val content = results.entries.joinToString("\n\n") { "${it.key}\n${it.value}" }
            .ifBlank { "未找到；可通过 index_status 查看索引覆盖情况" }
        val sources = if (results.keys.any(LocalContentSource::isRecordingReference)) {
            setOf(LocalContentSource.RECORDING)
        } else emptySet()
        return ToolResult(content, localSources = sources)
    }

    private fun searchHits(fs: SafeFileSystem, query: String): Map<String, String> {
        require(query.isNotBlank() && query.length<=200){"查询长度应为1..200字"}
        val terms=query.trim().split(Regex("\\s+")).filter{it.isNotBlank()}.take(12)
        val expression=terms.joinToString(" AND "){term->
            val quoted=term.replace("\"","\"\"")
            "\"$quoted${if(ASCII_WORD.matches(term))"*" else ""}\""
        }
        val results=linkedMapOf<String,String>()
        fun collect(sql:String,args:Array<String>){readableDatabase.rawQuery(sql,args).use{cursor->while(results.size<100 && cursor.moveToNext()){
            val path=cursor.getString(0)
            if(runCatching{fs.resolve(path).isFile}.getOrDefault(false))results.putIfAbsent(path,cursor.getString(1))
        }}}
        collect("SELECT path,snippet(content,'[',']','…',1,32) FROM content WHERE content MATCH ? LIMIT 200",arrayOf(expression))
        if(results.size<100){
            // Unicode lowercase cannot change or produce Han ideographs or ASCII digits.
            fun position(column:String, literal:Boolean)=if(literal)"instr($column,?)" else "instr(lower($column),lower(?))"
            val predicates=terms.map{it to isCaseInvariantTerm(it)}.sortedByDescending{it.second}
            val allTerms=predicates.joinToString(" AND "){(_,literal)->
                "(${position("body",literal)}>0 OR ${position("path",literal)}>0)"
            }
            val firstMatch=position("body",isCaseInvariantTerm(terms.first()))
            collect("SELECT path,substr(body,max(1,$firstMatch-80),300) FROM content WHERE $allTerms LIMIT 200",
                (listOf(terms.first())+predicates.flatMap{(term,_)->listOf(term,term)}).toTypedArray())
        }
        return results
    }
    private class ReasonCounts {
        private class Entry(var count: Int = 0, val paths: MutableList<String> = mutableListOf())
        private val entries = sortedMapOf<String, Entry>()
        var total = 0
            private set

        fun add(reason: String, path: String) {
            val entry = entries.getOrPut(reason) { Entry() }
            entry.count++
            if (entry.paths.size < MAX_REASON_SAMPLES) entry.paths += path
            total++
        }

        fun save(db: SQLiteDatabase, category: String) {
            fun insert(reason: String, count: Int, paths: List<String>) = db.execSQL(
                "INSERT INTO index_build_log(category,reason,total,samples) VALUES(?,?,?,?)",
                arrayOf(category, reason, count, JSONArray(paths).toString()),
            )
            // Store category totals even for a clean build, so it differs from no build yet.
            insert("", total, emptyList())
            entries.forEach { (reason, entry) -> insert(reason, entry.count, entry.paths) }
        }

        override fun toString() = entries.entries.joinToString(",") { "${it.key}:${it.value.count}" }.ifEmpty { "none" }
    }
    companion object {
        const val MAX_FILES=10000
        private const val MAX_BODY_CHARS=512*1024
        private const val MAX_REASON_SAMPLES=50
        private val ASCII_WORD=Regex("[a-zA-Z0-9]+")
        // Use the explicit Script property alias for compatibility with Android ICU and JVM.
        private val CASE_INVARIANT_TERM=Regex("[\\p{script=Han}0-9]+")

        internal fun isCaseInvariantTerm(term:String):Boolean = CASE_INVARIANT_TERM.matches(term)
    }
}
