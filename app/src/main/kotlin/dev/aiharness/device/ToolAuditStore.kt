package dev.aiharness.device

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.*
import java.security.MessageDigest

@Singleton
class ToolAuditStore @Inject constructor(@ApplicationContext context:Context):SQLiteOpenHelper(context,"tool-audit.db",null,1){
    override fun onCreate(db:SQLiteDatabase){db.execSQL("CREATE TABLE audit(id INTEGER PRIMARY KEY AUTOINCREMENT,time INTEGER NOT NULL,tool TEXT NOT NULL,args TEXT NOT NULL,result TEXT NOT NULL,undo_token TEXT)")}
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int){}
    @Synchronized fun record(tool:String,args:String,result:String){
        val undo=Regex("undo_token=([a-f0-9-]{36})").find(result)?.groupValues?.get(1)
            ?: if(tool in setOf("audit_undo","file_restore","archive_undo","rename_undo","system_undo"))runCatching{Json.parseToJsonElement(args).jsonObject["undo_token"]?.jsonPrimitive?.contentOrNull}.getOrNull() else null
        val value=android.content.ContentValues().apply{put("time",System.currentTimeMillis());put("tool",tool);put("args",redact(args));put("result",redactResult(result));put("undo_token",undo)}
        writableDatabase.insertOrThrow("audit",null,value)
    }
    @Synchronized fun recordTodo(action: String, todoId: String?, at: Long, status: TodoAuditStatus) {
        require(action in dev.aiharness.core.engine.TodoToolNames.all)
        val value = android.content.ContentValues().apply {
            put("time", at)
            put("tool", action)
            put("args", buildJsonObject { if (todoId != null) put("todo_id", todoId) }.toString())
            put("result", status.name)
        }
        writableDatabase.insertOrThrow("audit", null, value)
    }

    /** Typed mail entry: never pass arguments, attachment paths, previews, or provider errors here. */
    @Synchronized internal fun recordMail(alias: String, domains: List<String>, result: MailAuditResult) {
        val value = android.content.ContentValues().apply {
            put("time", System.currentTimeMillis())
            put("tool", "mail_delivery")
            put("args", buildJsonObject {
                put("account_alias", alias)
                put("recipient_domains", buildJsonArray { domains.forEach { add(JsonPrimitive(it)) } })
            }.toString())
            put("result", result.name)
        }
        writableDatabase.insertOrThrow("audit", null, value)
    }

    /** A separate, metadata-only row. The caller must deny egress if insertOrThrow fails. */
    @Synchronized fun recordLocalContentDecision(sessionId: String, destination: String, sources: Set<dev.aiharness.core.engine.LocalContentSource>, decision: String) {
        require(decision in setOf("approved", "denied", "timeout", "cancelled", "unavailable"))
        val value = android.content.ContentValues().apply {
            put("time", System.currentTimeMillis())
            put("tool", "local_content_cloud")
            put("args", buildJsonObject {
                put("session_id", sessionId)
                put("destination", destination)
                put("sources", buildJsonArray { sources.sortedBy { it.name }.forEach { add(JsonPrimitive(it.name)) } })
            }.toString())
            put("result", decision)
        }
        writableDatabase.insertOrThrow("audit", null, value)
    }

    fun query(offset:Int=0):String = readableDatabase.rawQuery("SELECT id,time,tool,args,result,undo_token FROM audit ORDER BY id DESC LIMIT 100 OFFSET ?",arrayOf(offset.coerceAtLeast(0).toString())).use { c ->
        buildJsonArray {while(c.moveToNext())add(buildJsonObject{put("id",c.getLong(0));put("time",c.getLong(1));put("tool",c.getString(2));put("args",c.getString(3));put("result",c.getString(4));put("undo_token",c.getString(5).orEmpty());put("undo_available",!c.isNull(5));put("reversibility",if(!c.isNull(5))"token_recorded; conflict/access checks apply" else "no_inverse; read-only or external effect")})}.toString()
    }
    private fun redact(raw:String):String = runCatching{
        fun clean(e:JsonElement):JsonElement=when(e){
            is JsonObject->JsonObject(e.mapValues{(k,v)->if(k.lowercase() in setOf("path","destination","name","offset","length","engine","level","to_trash","overwrite","undo_token","capability"))v else JsonPrimitive("<redacted>")})
            else -> JsonPrimitive("<redacted>")
        }
        clean(Json.parseToJsonElement(raw)).toString()
    }.getOrDefault("<redacted>")
    private fun redactResult(value:String):String {
        val digest=MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString(""){"%02x".format(it)}
        return "bytes=${value.toByteArray().size};sha256=$digest;status=${if(value.startsWith("ERROR"))"error" else "recorded"}"
    }
}
