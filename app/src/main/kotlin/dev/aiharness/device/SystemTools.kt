package dev.aiharness.device

import android.app.*
import android.content.*
import android.net.Uri
import android.os.Build
import android.database.Cursor
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import android.provider.CallLog.Calls
import android.provider.ContactsContract
import android.provider.Telephony
import android.util.Patterns
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.BuildConfig
import dev.aiharness.agent.*
import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

@Singleton
class SystemTools @Inject constructor(@ApplicationContext private val context:Context,private val capabilities:CapabilityBroker){
    private val prefs=context.getSharedPreferences("scheduled-tools",Context.MODE_PRIVATE)
    fun definitions(fs:SafeFileSystem):List<ToolDefinition> = listOf(
        tool("media_query","默认只返回授权媒体的总数/MIME摘要，不暴露文件名。details=true按offset/limit分页明细（默认20，最多50）；query按名称过滤；kind=image|video|audio。URI撤权失效。",true){a->
            val kind=a.s("kind","image");require(capabilities.granted(if(kind=="audio")"audio" else "photos")){"请先permission_request photos/audio"}
            val uri=when(kind){"image"->android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI;"video"->android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI;"audio"->android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;else->error("未知媒体类型")}
            val details=a["details"]?.jsonPrimitive?.booleanOrNull==true;val offset=a.i("offset").coerceIn(0,100000);val limit=a.i("limit",20).coerceIn(1,50)
            val query=a.s("query").take(200);val selection=if(query.isBlank())null else "_display_name LIKE ?";val selectionArgs=if(query.isBlank())null else arrayOf("%$query%")
            val data=context.contentResolver.query(uri,if(details)arrayOf("_id","_display_name","_size","mime_type") else arrayOf("mime_type"),selection,selectionArgs,"date_added DESC, _id DESC")?.use{c->buildJsonObject{
                put("kind",kind);put("total_authorized",c.count);put("details",details)
                if(details){put("offset",offset);put("limit",limit);val rows=buildJsonArray{if(c.moveToPosition(offset)){var count=0;do{add(buildJsonObject{put("uri",ContentUris.withAppendedId(uri,c.getLong(0)).toString());put("name",c.getString(1));put("bytes",c.getLong(2));put("mime",c.getString(3))});count++}while(count<limit && c.moveToNext())}};put("items",rows);if(offset+rows.size<c.count)put("next_offset",offset+rows.size)}
                else{val types=mutableMapOf<String,Int>();var scanned=0;while(c.moveToNext() && scanned++<1000){val mime=c.getString(0)?:"unknown";types[mime]=(types[mime]?:0)+1};put("mime_sample",buildJsonObject{types.forEach{(k,v)->put(k,v)}});put("sample_limit",1000);put("hint","显式details=true读取所需分页；支持query过滤")}
            }.toString()}.orEmpty()
            ToolResult(data+"\nURI为临时访问能力，撤权后需重新选择。")
        },
        tool("media_import","把当前可访问的MediaStore content URI复制到工作目录新文件destination，单文件32MB。URI过期或SecurityException提示重新选择。",false){a->
            val uri=Uri.parse(a.s("uri"));require(uri.scheme=="content" && uri.authority=="media"){"仅接受媒体库URI"}
            require(capabilities.granted("photos") || capabilities.granted("audio")){"需重新申请媒体访问权限"}
            val dst=fs.mutable(a.s("destination"));require(!dst.exists());dst.parentFile?.mkdirs()
            try{context.contentResolver.openInputStream(uri)?.use{input->dst.outputStream().use{out->val buf=ByteArray(8192);var total=0L;while(true){val n=input.read(buf);if(n<0)break;total+=n;require(total<=32L*1024*1024);out.write(buf,0,n)}}}?:error("媒体不可读")}catch(e:Exception){dst.delete();throw IllegalStateException("媒体URI失效或权限不足，请重新选择：${e.message}",e)}
            ToolResult("已导入 ${dst.path}")
        }, 
        tool("clipboard_read","读取前台剪贴板；后台拒绝。",true){_->onMain{foreground();val clip=context.getSystemService(ClipboardManager::class.java).primaryClip;ToolResult(clip?.takeIf{it.itemCount>0}?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty())}},
        tool("clipboard_write","写前台剪贴板text，L1审批。",false){a->onMain{foreground();context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Further AI Harness",a.s("text")));ToolResult("已写剪贴板")}},
        tool("intent_view","用户可见地打开http/https链接或已授权path文件；不接受任意Intent/shell。",false){a->onMain{
            capabilities.ensureForeground();val intent=if(a.s("path").isNotBlank())fileIntent(fs,a,"android.intent.action.VIEW") else {
                val uri=Uri.parse(a.s("url"));require(uri.scheme in setOf("https","http"));Intent(Intent.ACTION_VIEW,uri)
            };launch(intent);ToolResult("已打开系统查看器")
        }},
        tool("intent_send","用户可见地通过系统分享器发送text或path文件，L2确认，URI临时授权。",false){a->onMain{
            capabilities.ensureForeground();val intent=if(a.s("path").isNotBlank())fileIntent(fs,a,Intent.ACTION_SEND) else Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,a.s("text"))
            launch(Intent.createChooser(intent,"分享"));ToolResult("已打开系统分享器；接收方由用户选择")
        }},
        tool("notification_post","发本应用通知，需要notifications运行时授权与L1审批。",false){a->
            require(capabilities.granted("notifications")){"缺少通知权限，请permission_request notifications"};post(context,a.i("id",1001),a.s("title","Further AI Harness"),a.s("text"));ToolResult("已发通知")
        },
        tool("notification_list","仅列出本应用当前通知，不读取其他应用通知。",true){_->
            val list=context.getSystemService(NotificationManager::class.java).activeNotifications
            ToolResult(list.joinToString("\n"){"${it.id} ${it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)}"}.ifBlank{"本应用无活动通知"})
        },
        tool("calendar_query","读取日历或事件，calendar_id可选，start/end为毫秒，最多100条。",true){a->
            require(capabilities.granted("calendar")){"缺少calendar权限"}
            val events=a.l("start")>0
            val uri=if(events)CalendarContract.Events.CONTENT_URI else CalendarContract.Calendars.CONTENT_URI
            val columns=if(events)arrayOf("_id","title","dtstart","dtend","calendar_id") else arrayOf("_id","calendar_displayName","account_name")
            val selection=if(events)"dtstart>=? AND dtstart<=?" else null
            val args=if(events)arrayOf(a.l("start").toString(),a.l("end",Long.MAX_VALUE).toString()) else null
            ToolResult(context.contentResolver.query(uri,columns,selection,args,null)?.use{c->buildList{var n=0;while(c.moveToNext() && n++<100)add(columns.indices.joinToString(" | "){"${columns[it]}=${c.getString(it)}"})}.joinToString("\n")}.orEmpty())
        },
        tool("calendar_insert","在calendar_id新建事件title/start/end，L2确认；返回逆操作token。",false){a->
            require(capabilities.granted("calendar"));require(a.l("end")>a.l("start") && a.l("start")>0)
            val values=ContentValues().apply{put(CalendarContract.Events.CALENDAR_ID,a.l("calendar_id"));put(CalendarContract.Events.TITLE,a.s("title"));put(CalendarContract.Events.DTSTART,a.l("start"));put(CalendarContract.Events.DTEND,a.l("end"));put(CalendarContract.Events.EVENT_TIMEZONE,java.util.TimeZone.getDefault().id)}
            val uri=context.contentResolver.insert(CalendarContract.Events.CONTENT_URI,values)?:error("日历插入失败")
            val token=java.util.UUID.randomUUID().toString();check(prefs.edit().putString("undo-$token","calendar:"+calendarSnapshot(uri)).commit())
            ToolResult("已建日历事件 $uri\nundo_token=$token")
        },
        tool("calendar_update","按id更新标题和起止时间，L2确认；保存旧值供system_undo。",false){a->
            require(capabilities.granted("calendar"));val uri=ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI,a.l("id"))
            val old=calendarSnapshot(uri)
            val values=ContentValues().apply{if(a.containsKey("title"))put("title",a.s("title"));if(a.containsKey("start"))put("dtstart",a.l("start"));if(a.containsKey("end"))put("dtend",a.l("end"))}
            require(context.contentResolver.update(uri,values,null,null)==1)
            val token=java.util.UUID.randomUUID().toString();val record=buildJsonObject{put("old",old);put("expected",calendarSnapshot(uri))}
            check(prefs.edit().putString("undo-$token","calendar_update:$record").commit());ToolResult("已更新\nundo_token=$token")
        },
        tool("calendar_delete", "按 id 删除日历事件并保存快照，返回撤销令牌。恢复时事件 ID 会改变。", false,
            schema = """{"type":"object","properties":{"id":{"type":"integer","minimum":1}},"required":["id"],"additionalProperties":false}""",
        ) { a -> deleteCalendarEvent(a.positiveId("id")) },
        tool("calendar_reminder", "按 event_id 查询、添加或移除提醒。添加需 minutes；移除需 reminder_id；写入返回撤销令牌。", false,
            schema = """{"type":"object","properties":{"action":{"enum":["list","add","remove"]},"event_id":{"type":"integer","minimum":1},"minutes":{"type":"integer","minimum":-1},"method":{"enum":["alert","email","sms","default"],"default":"alert"},"reminder_id":{"type":"integer","minimum":1}},"required":["action","event_id"],"additionalProperties":false}""",
        ) { a -> calendarChildren(a, REMINDER) },
        tool("calendar_attendees", "按 event_id 查询、添加或移除参会人。添加需 email，可填 name；移除需 attendee_id；写入返回撤销令牌。", false,
            schema = """{"type":"object","properties":{"action":{"enum":["list","add","remove"]},"event_id":{"type":"integer","minimum":1},"name":{"type":"string"},"email":{"type":"string","format":"email"},"attendee_id":{"type":"integer","minimum":1}},"required":["action","event_id"],"additionalProperties":false}""",
        ) { a -> calendarChildren(a, ATTENDEE) },
        tool("phone_dial", "在前台打开系统拨号盘并预填号码，不拨出电话。", false,
            schema = """{"type":"object","properties":{"number":{"type":"string","maxLength":32}},"required":["number"],"additionalProperties":false}""",
        ) { a ->
            val number = a.s("number")
            require(SystemPhoneNumbers.valid(number)) { "号码无效；最多 32 字符，只允许数字、+、*、#、空格和连字符" }
            openSystemUi(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number.trim(), null)), "已打开拨号盘；未拨打电话")
        },
        tool("sms_compose", "在前台打开系统短信编辑器；号码可用逗号或分号分隔，由用户发送。", false,
            schema = """{"type":"object","properties":{"number":{"type":"string"},"text":{"type":"string","maxLength":1000}},"required":["number"],"additionalProperties":false}""",
        ) { a ->
            val recipients = requireNotNull(SystemPhoneNumbers.smsRecipients(a.s("number"))) { "收件人号码无效；多个号码请用逗号或分号分隔" }
            val text = a.s("text")
            require(text.length <= 1000) { "短信正文最多 1000 字符" }
            val intent = Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", recipients, null)).putExtra("sms_body", text)
            openSystemUi(intent, "已打开短信编辑器；未发送短信")
        },
        tool("contacts_insert", "在前台打开系统联系人编辑器，预填姓名、电话或邮箱。可给 contact_id 来编辑已有联系人（需联系人权限）；由用户保存。", false,
            schema = """{"type":"object","properties":{"name":{"type":"string"},"phone":{"type":"string"},"email":{"type":"string"},"contact_id":{"type":"integer","minimum":1}},"additionalProperties":false}""",
        ) { a -> openContactEditor(a) },
        tool("contacts_query","读取联系人显示名和电话，query可选，最多100条，L2审批。",true){a->
            require(capabilities.granted("contacts")){"缺少contacts权限"}
            val uri=ContactsContract.CommonDataKinds.Phone.CONTENT_URI;val cols=arrayOf("display_name","data1")
            ToolResult(context.contentResolver.query(uri,cols,"display_name LIKE ?",arrayOf("%${a.s("query")}%"),null)?.use{c->buildList{var n=0;while(c.moveToNext() && n++<100)add("${c.getString(0)} | ${c.getString(1)}")}.joinToString("\n")}.orEmpty())
        },
        tool("app_list","列可启动应用。侧载版包含声明QUERY_ALL_PACKAGES的查询能力；Play版仅可见启动器应用。",true){_->
            val intent=Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION") val apps=context.packageManager.queryIntentActivities(intent,0)
            ToolResult(apps.distinctBy{it.activityInfo.packageName}.take(300).joinToString("\n"){"${it.activityInfo.packageName} | ${it.loadLabel(context.packageManager)}"})
        },
        tool("app_launch","用户可见地启动package启动器；需要时先恢复Harness前台；区分包不可见、无启动器、禁用和系统拒绝。",false){a->onMain{
            val pkg=a.s("package");require(Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+").matches(pkg)){"APP_PACKAGE_INVALID：$pkg"}
            val info=try{@Suppress("DEPRECATION") context.packageManager.getApplicationInfo(pkg,0)}catch(_:android.content.pm.PackageManager.NameNotFoundException){error("APP_NOT_FOUND_OR_NOT_VISIBLE：包未安装或受Android包查询限制：$pkg；可先用app_list核对")}
            require(info.enabled){"APP_DISABLED：应用已被停用：$pkg"}
            val intent=context.packageManager.getLaunchIntentForPackage(pkg)?:error("APP_NO_LAUNCHER：包可见但没有Launcher Activity：$pkg")
            if(pkg==context.packageName)intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            capabilities.ensureForeground();launch(intent);ToolResult("已请求启动 $pkg；系统是否显示目标取决于Android启动策略")
        }},
        tool("task_schedule","安排本机通知提醒id/title/text/at（毫秒）。exact=true需exact_alarm特殊权限；不执行模型/文件/网络操作。",false){a->
            require(capabilities.granted("notifications"));val at=a.l("at");require(at>System.currentTimeMillis());val id=a.i("id");require(id>0)
            val intent=Intent(context,ToolAlarmReceiver::class.java).setAction("task:$id").putExtra("id",id).putExtra("title",a.s("title","Further AI Harness")).putExtra("text",a.s("text"))
            val p=PendingIntent.getBroadcast(context,id,intent,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val alarm=context.getSystemService(AlarmManager::class.java)
            val exact=a["exact"]?.jsonPrimitive?.booleanOrNull==true
            if(exact){require(capabilities.granted("exact_alarm")){"缺少exact_alarm授权"};alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,p)}else alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,p)
            val token=java.util.UUID.randomUUID().toString();prefs.edit().putString("task-$id",a.toString()).putString("undo-$token","task:$id").commit()
            ToolResult("提醒已安排 id=$id exact=$exact；重启设备后需重新安排\nundo_token=$token")
        },
        tool("task_cancel","取消本应用id提醒。",false){a->cancel(a.i("id"));ToolResult("已取消")},
        tool("system_undo","按 undo_token 撤销日历事件、提醒、参会人操作或本应用的定时提醒。",false){a->
            undoAction(a.s("undo_token"))
        },
    ) + if (BuildConfig.SIDELOAD) listOf(
        tool("calllog_query", "只读查询通话记录，按号码或缓存姓名匹配；since 为毫秒时间戳，默认 20 条，最多 100 条。需 call_log 授权。", true,
            schema = """{"type":"object","properties":{"query":{"type":"string"},"since":{"type":"integer","minimum":0},"limit":{"type":"integer","minimum":1,"maximum":100,"default":20}},"additionalProperties":false}""",
        ) { a -> queryCallLog(a) },
        tool("sms_query", "只读查询收件箱或已发送短信，按号码或正文匹配；since 为毫秒时间戳，默认 20 条，最多 50 条。默认过滤验证码；include_codes=true 需 L2 审批。需 sms 授权。", true,
            schema = """{"type":"object","properties":{"box":{"enum":["inbox","sent"],"default":"inbox"},"query":{"type":"string"},"since":{"type":"integer","minimum":0},"limit":{"type":"integer","minimum":1,"maximum":50,"default":20},"include_codes":{"type":"boolean","default":false}},"additionalProperties":false}""",
        ) { a -> querySms(a) },
    ) else emptyList()

    @Synchronized
    private fun undoAction(token: String): ToolResult {
        val key = "undo-$token"
        val value = prefs.getString(key, null) ?: error("撤销令牌不存在")
        val (kind, payload) = value.split(':', limit = 2)
        val result = when (kind) {
            "calendar" -> {
                requireCalendar()
                val event = Json.parseToJsonElement(payload).jsonObject
                val uri = ContentUris.withAppendedId(Events.CONTENT_URI, event.l("id"))
                require(calendarSnapshot(uri) == payload) { "事件已变化，拒绝撤销" }
                require(context.contentResolver.delete(uri, null, null) == 1) { "未能撤销新建事件" }
                "已撤销"
            }
            "calendar_update" -> {
                requireCalendar()
                val record = Json.parseToJsonElement(payload).jsonObject
                val old = Json.parseToJsonElement(record.s("old")).jsonObject
                val uri = ContentUris.withAppendedId(Events.CONTENT_URI, old.l("id"))
                require(calendarSnapshot(uri) == record.s("expected")) { "事件已变化，拒绝撤销覆盖" }
                require(context.contentResolver.update(uri, old.toValues(CALENDAR_FIELDS), null, null) == 1) { "未能撤销事件更新" }
                "已撤销"
            }
            "calendar_delete" -> restoreCalendarEvent(Json.parseToJsonElement(payload).jsonObject)
            "reminder_add", "attendee_add" -> {
                requireCalendar()
                val child = if (kind == "reminder_add") REMINDER else ATTENDEE
                val expected = prefs.getString("undo-expected-$token", null) ?: error("撤销快照不存在")
                val id = payload.toLong()
                require(CalendarRowSnapshot.matches(expected, childRows(child, id = id).singleOrNull())) { "${child.label}已变化，拒绝撤销" }
                require(deleteChild(child, Json.parseToJsonElement(expected).jsonObject) == 1) { "${child.label}已变化，拒绝撤销" }
                "已撤销新增${child.label}"
            }
            "reminder_remove", "attendee_remove" -> {
                requireCalendar()
                val child = if (kind == "reminder_remove") REMINDER else ATTENDEE
                val old = Json.parseToJsonElement(payload).jsonObject
                requireActiveEvent(old.l(child.eventColumn))
                require(childRows(child, id = old.l("id")).isEmpty()) { "原${child.label} ID 已存在，拒绝撤销" }
                val uri = context.contentResolver.insert(child.uri, old.toValues(child.columns)) ?: error("恢复${child.label}失败")
                "已恢复${child.label}，${child.idArgument}=${ContentUris.parseId(uri)}"
            }
            "task" -> { cancel(payload.toInt()); "已撤销" }
            else -> error("未知系统逆操作")
        }
        check(prefs.edit().remove(key).remove("undo-expected-$token").commit()) { "未能清除已使用的撤销令牌" }
        return ToolResult(result)
    }
    private fun requireCalendar() {
        require(capabilities.granted("calendar")) { "缺少日历权限，请先申请 calendar 授权" }
    }

    private fun JsonObject.positiveId(key: String): Long = l(key).also {
        require(it > 0) { "$key 必须是正整数" }
    }

    private fun recordUndo(kind: String, payload: String, expected: String? = null): String {
        val token = UUID.randomUUID().toString()
        val edit = prefs.edit().putString("undo-$token", "$kind:$payload")
        if (expected != null) edit.putString("undo-expected-$token", expected)
        check(edit.commit()) { "未能保存撤销令牌" }
        return "undo_token=$token"
    }

    private fun eventSnapshot(id: Long): JsonObject? {
        val uri = ContentUris.withAppendedId(Events.CONTENT_URI, id)
        val cursor = context.contentResolver.query(uri, CALENDAR_FIELDS, "${Events.DELETED}=0", null, null)
            ?: error("事件不可读")
        return cursor.use { if (it.moveToFirst()) it.snapshot(CALENDAR_FIELDS, id) else null }
    }

    private fun requireActiveEvent(id: Long): JsonObject =
        requireNotNull(eventSnapshot(id)) { "事件不存在或不可读" }

    private fun deleteCalendarEvent(id: Long): ToolResult {
        requireCalendar()
        val event = requireActiveEvent(id)
        val snapshot = buildJsonObject {
            put("event", event)
            put("reminders", JsonArray(childRows(REMINDER, eventId = id)))
            put("attendees", JsonArray(childRows(ATTENDEE, eventId = id)))
        }
        require(context.contentResolver.delete(Events.CONTENT_URI, "${Events._ID}=? AND ${Events.DELETED}=0", arrayOf(id.toString())) == 1) { "未能删除事件" }
        return ToolResult("已删除日历事件 id=$id\n${recordUndo("calendar_delete", snapshot.toString())}")
    }

    private fun restoreCalendarEvent(snapshot: JsonObject): String {
        requireCalendar()
        val event = snapshot.getValue("event").jsonObject
        require(eventSnapshot(event.l("id")) == null) { "原事件 ID 已存在，拒绝撤销" }
        val reminders = snapshot.getValue("reminders").jsonArray
        val attendees = snapshot.getValue("attendees").jsonArray
        // 一次事务；子记录引用新事件，避免恢复到已删除的原 ID 或只恢复部分记录。
        val operations = arrayListOf(
            ContentProviderOperation.newInsert(Events.CONTENT_URI)
                .withValues(event.toValues(CALENDAR_FIELDS, omitNulls = true)).build(),
        )
        for ((child, rows) in listOf(REMINDER to reminders, ATTENDEE to attendees)) {
            for (row in rows) {
                operations += ContentProviderOperation.newInsert(child.uri)
                    .withValues(row.jsonObject.toValues(child.fields, omitNulls = true))
                    .withValueBackReference(child.eventColumn, 0).build()
            }
        }
        val restored = context.contentResolver.applyBatch(CalendarContract.AUTHORITY, operations)
        val id = ContentUris.parseId(requireNotNull(restored.first().uri) { "恢复事件失败" })
        return "已恢复日历事件 id=$id；提醒 ${reminders.size} 条，参会人 ${attendees.size} 位"
    }

    private data class CalendarChild(
        val kind: String,
        val label: String,
        val uri: Uri,
        val eventColumn: String,
        val idArgument: String,
        val fields: Array<String>,
    ) {
        val columns = arrayOf(eventColumn, *fields)
        val projection = arrayOf("_id", *columns)
    }

    private fun childRows(child: CalendarChild, eventId: Long? = null, id: Long? = null): List<JsonObject> {
        val uri = if (id != null) ContentUris.withAppendedId(child.uri, id) else child.uri
        val selection = if (id == null) "${child.eventColumn}=?" else null
        val args = if (id == null) arrayOf(requireNotNull(eventId).toString()) else null
        val cursor = context.contentResolver.query(uri, child.projection, selection, args, null)
            ?: error("无法读取${child.label}")
        return cursor.use { buildList { while (it.moveToNext()) add(it.snapshot(child.columns, it.getLong(0), offset = 1)) } }
    }

    private fun deleteChild(child: CalendarChild, snapshot: JsonObject): Int {
        // 同时比对 ID、父事件和字段，防止覆盖读取快照后发生的外部修改。
        val args = mutableListOf(snapshot.l("id").toString())
        // CalendarProvider joins Events and Calendars when it resolves an attendee selection.
        val idColumn = if (child == ATTENDEE) "Attendees._id" else "_id"
        val selection = child.columns.joinToString(" AND ", prefix = "$idColumn=? AND ") { column ->
            val value = snapshot[column]?.jsonPrimitive?.contentOrNull
            if (value == null) "$column IS NULL" else "$column=?".also { args += value }
        }
        return context.contentResolver.delete(child.uri, selection, args.toTypedArray())
    }

    private fun calendarChildren(a: JsonObject, child: CalendarChild): ToolResult {
        requireCalendar()
        val eventId = a.positiveId("event_id")
        requireActiveEvent(eventId)
        return when (a.s("action")) {
            "list" -> ToolResult(buildJsonObject {
                put("event_id", eventId)
                put("items", JsonArray(childRows(child, eventId = eventId)))
            }.toString())
            "add" -> {
                val values = ContentValues().apply {
                    put(child.eventColumn, eventId)
                    if (child == REMINDER) {
                        val minutes = a.i("minutes", Int.MIN_VALUE)
                        require(minutes >= -1) { "minutes 必须是大于或等于 -1 的整数" }
                        val method = when (a.s("method", "alert")) {
                            "alert" -> Reminders.METHOD_ALERT
                            "email" -> Reminders.METHOD_EMAIL
                            "sms" -> Reminders.METHOD_SMS
                            "default" -> Reminders.METHOD_DEFAULT
                            else -> error("未知提醒方式")
                        }
                        put(Reminders.MINUTES, minutes)
                        put(Reminders.METHOD, method)
                    } else {
                        val email = a.s("email").trim()
                        require(Patterns.EMAIL_ADDRESS.matcher(email).matches()) { "参会人邮箱格式无效" }
                        put(Attendees.ATTENDEE_EMAIL, email)
                        a.s("name").takeIf { it.isNotBlank() }?.let { put(Attendees.ATTENDEE_NAME, it) }
                        put(Attendees.ATTENDEE_TYPE, Attendees.TYPE_REQUIRED)
                        put(Attendees.ATTENDEE_RELATIONSHIP, Attendees.RELATIONSHIP_ATTENDEE)
                        put(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_NONE)
                    }
                }
                val uri = context.contentResolver.insert(child.uri, values) ?: error("添加${child.label}失败")
                val id = ContentUris.parseId(uri)
                val expected = childRows(child, id = id).single()
                ToolResult("已添加${child.label}，${child.idArgument}=$id\n${recordUndo("${child.kind}_add", id.toString(), expected.toString())}")
            }
            "remove" -> {
                val id = a.positiveId(child.idArgument)
                val old = childRows(child, id = id).singleOrNull()
                require(old != null && old.l(child.eventColumn) == eventId) { "该事件下找不到${child.label}" }
                require(deleteChild(child, old) == 1) { "${child.label}已变化，未移除" }
                ToolResult("已移除${child.label}\n${recordUndo("${child.kind}_remove", old.toString())}")
            }
            else -> error("action 必须为 list、add 或 remove")
        }
    }

    private suspend fun openSystemUi(intent: Intent, result: String): ToolResult = onMain {
        foreground()
        launch(intent)
        ToolResult(result)
    }

    private suspend fun openContactEditor(a: JsonObject): ToolResult {
        foreground()
        val intent = if ("contact_id" !in a) {
            Intent(ContactsContract.Intents.Insert.ACTION).setType(ContactsContract.RawContacts.CONTENT_TYPE)
        } else {
            require(capabilities.granted("contacts")) { "查找联系人需先申请 contacts 授权" }
            val uri = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, a.positiveId("contact_id"))
            val lookup = ContactsContract.Contacts.getLookupUri(context.contentResolver, uri) ?: error("联系人不存在")
            Intent(Intent.ACTION_EDIT, lookup).putExtra("finishActivityOnSaveCompleted", true)
        }
        for ((arg, extra) in listOf(
            "name" to ContactsContract.Intents.Insert.NAME,
            "phone" to ContactsContract.Intents.Insert.PHONE,
            "email" to ContactsContract.Intents.Insert.EMAIL,
        )) {
            if (arg in a) intent.putExtra(extra, a.s(arg))
        }
        return openSystemUi(intent, "已打开联系人编辑器；由用户确认保存")
    }

    private fun queryCallLog(a: JsonObject): ToolResult {
        require(capabilities.granted("call_log")) { "缺少通话记录权限，请先申请 call_log 授权" }
        val query = a.s("query").trim()
        val limit = a.l("limit", 20).coerceIn(1, 100).toInt()
        val since = a.l("since").coerceAtLeast(0)
        val columns = arrayOf(Calls.NUMBER, Calls.CACHED_NAME, Calls.TYPE, Calls.DATE, Calls.DURATION)
        val cursor = context.contentResolver.query(Calls.CONTENT_URI, columns, "${Calls.DATE}>=?", arrayOf(since.toString()), Calls.DEFAULT_SORT_ORDER)
            ?: error("无法读取通话记录")
        val items = cursor.use { c -> buildList {
            while (size < limit && c.moveToNext()) {
                val number = c.getString(0).orEmpty()
                val name = c.getString(1).orEmpty()
                if (!number.contains(query, ignoreCase = true) && !name.contains(query, ignoreCase = true)) continue
                add(buildJsonObject {
                    put("number", number)
                    put("cached_name", name)
                    put("type", when (c.getInt(2)) {
                        Calls.INCOMING_TYPE -> "incoming"
                        Calls.OUTGOING_TYPE -> "outgoing"
                        Calls.MISSED_TYPE -> "missed"
                        Calls.REJECTED_TYPE -> "rejected"
                        Calls.BLOCKED_TYPE -> "blocked"
                        Calls.VOICEMAIL_TYPE -> "voicemail"
                        else -> "unknown"
                    })
                    put("date", Instant.ofEpochMilli(c.getLong(3)).toString())
                    put("duration_seconds", c.getLong(4))
                })
            }
        } }
        return ToolResult(buildJsonObject { put("limit", limit); put("items", JsonArray(items)) }.toString())
    }

    private fun querySms(a: JsonObject): ToolResult {
        require(capabilities.granted("sms")) { "缺少短信权限，请先申请 sms 授权" }
        val box = a.s("box", "inbox")
        val uri = when (box) {
            "inbox" -> Telephony.Sms.Inbox.CONTENT_URI
            "sent" -> Telephony.Sms.Sent.CONTENT_URI
            else -> error("box 必须为 inbox 或 sent")
        }
        val query = a.s("query").trim()
        val limit = a.l("limit", 20).coerceIn(1, 50).toInt()
        val since = a.l("since").coerceAtLeast(0)
        val includeCodes = (a["include_codes"] as? JsonPrimitive)?.booleanOrNull == true
        val columns = arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.BODY, Telephony.Sms.READ)
        val cursor = context.contentResolver.query(uri, columns, "${Telephony.Sms.DATE}>=?", arrayOf(since.toString()), Telephony.Sms.DEFAULT_SORT_ORDER)
            ?: error("无法读取短信")
        var filtered = 0
        val items = cursor.use { c -> buildList {
            while (size < limit && c.moveToNext()) {
                val address = c.getString(0).orEmpty()
                val body = c.getString(2).orEmpty()
                if (!address.contains(query, ignoreCase = true) && !body.contains(query, ignoreCase = true)) continue
                if (!includeCodes && SmsCodeFilter.isVerificationCode(body)) {
                    filtered++
                    continue
                }
                add(buildJsonObject {
                    put("address", address)
                    put("date", Instant.ofEpochMilli(c.getLong(1)).toString())
                    put("body", body.take(500))
                    put("read", c.getInt(3) != 0)
                })
            }
        } }
        val data = buildJsonObject { put("box", box); put("limit", limit); put("items", JsonArray(items)) }
        return ToolResult(if (includeCodes) data.toString() else "$data\nfiltered_codes=$filtered")
    }

    private fun Cursor.snapshot(columns: Array<String>, id: Long, offset: Int = 0): JsonObject = buildJsonObject {
        for ((index, column) in columns.withIndex()) {
            val value = getString(index + offset)
            put(column, value?.let(::JsonPrimitive) ?: JsonNull)
        }
        put("id", id)
    }

    private fun JsonObject.toValues(columns: Array<String>, omitNulls: Boolean = false): ContentValues = ContentValues().apply {
        for (column in columns) {
            val value = this@toValues[column]?.jsonPrimitive?.contentOrNull
            if (value != null) put(column, value) else if (!omitNulls) putNull(column)
        }
    }

    suspend fun undo(token:String):ToolResult = definitions(SafeFileSystem(File(context.filesDir,"agent-files")))
        .first{it.name=="system_undo"}.executor.execute(buildJsonObject{put("undo_token",token)}.toString())
    fun hasUndo(token:String)=prefs.contains("undo-$token")
    private fun cancel(id:Int){val i=Intent(context,ToolAlarmReceiver::class.java).setAction("task:$id");val p=PendingIntent.getBroadcast(context,id,i,PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE);if(p!=null){context.getSystemService(AlarmManager::class.java).cancel(p);p.cancel()};prefs.edit().remove("task-$id").commit()}
    private fun calendarSnapshot(uri:Uri):String = context.contentResolver.query(uri,CALENDAR_FIELDS,null,null,null)?.use{c->
        require(c.moveToFirst()){"事件不存在"};buildJsonObject{CALENDAR_FIELDS.indices.forEach{index->if(c.isNull(index))put(CALENDAR_FIELDS[index],JsonNull) else put(CALENDAR_FIELDS[index],c.getString(index))};put("id",uri.lastPathSegment!!.toLong())}.toString()
    }?:error("事件不可读")
    private fun foreground(){require(capabilities.foreground){"必须在应用前台操作"}}
    private suspend fun onMain(action:suspend()->ToolResult)=withContext(Dispatchers.Main){action()}
    private fun launch(intent:Intent){try{capabilities.launchVisible(intent)}catch(e:android.content.ActivityNotFoundException){error("INTENT_HANDLER_NOT_FOUND：没有可处理此内容的应用")}catch(e:SecurityException){error("INTENT_SECURITY_DENIED：系统拒绝启动：${e.message}")}}
    private fun fileIntent(fs:SafeFileSystem,a:JsonObject,action:String):Intent {
        val src=fs.resolve(a.s("path"));require(src.isFile && src.length()<=32L*1024*1024){"分享单文件上限32MB"}
        val dir=File(context.cacheDir,"outgoing").apply{mkdirs()};dir.listFiles()?.filter{System.currentTimeMillis()-it.lastModified()>24*60*60_000L}?.forEach{it.delete()}
        val file=File(dir,"${System.nanoTime()}-${src.name}");src.copyTo(file)
        val uri=FileProvider.getUriForFile(context,context.packageName+".files",file)
        return Intent(action).apply{type=a.s("mime","application/octet-stream");if(action==Intent.ACTION_SEND)putExtra(Intent.EXTRA_STREAM,uri) else setDataAndType(uri,type);clipData=ClipData.newRawUri("file",uri);addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)}
    }
    private fun tool(name:String,desc:String,read:Boolean,schema:String=PARAMS,action:suspend(JsonObject)->ToolResult)=ToolDefinition(ToolSchema(name,desc,schema),read,false,ToolExecutor{raw->withContext(Dispatchers.IO){action(Json.parseToJsonElement(raw).jsonObject)}})
    companion object{
        private val REMINDER = CalendarChild("reminder", "提醒", Reminders.CONTENT_URI, Reminders.EVENT_ID, "reminder_id",
            arrayOf(Reminders.MINUTES, Reminders.METHOD))
        private val ATTENDEE = CalendarChild("attendee", "参会人", Attendees.CONTENT_URI, Attendees.EVENT_ID, "attendee_id",
            arrayOf(Attendees.ATTENDEE_NAME, Attendees.ATTENDEE_EMAIL, Attendees.ATTENDEE_RELATIONSHIP,
                Attendees.ATTENDEE_TYPE, Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_IDENTITY, Attendees.ATTENDEE_ID_NAMESPACE))
        private val CALENDAR_FIELDS=arrayOf("title","dtstart","dtend","eventTimezone","calendar_id","description","eventLocation","allDay","rrule","rdate","duration")
        val PARAMS="""{"type":"object","properties":{"details":{"type":"boolean"},"offset":{"type":"integer"},"limit":{"type":"integer"},"kind":{"type":"string"},"uri":{"type":"string"},"destination":{"type":"string"},"path":{"type":"string"},"url":{"type":"string"},"mime":{"type":"string"},"text":{"type":"string"},"title":{"type":"string"},"query":{"type":"string"},"package":{"type":"string"},"id":{"type":"integer"},"calendar_id":{"type":"integer"},"start":{"type":"integer"},"end":{"type":"integer"},"at":{"type":"integer"},"exact":{"type":"boolean"},"undo_token":{"type":"string"}}}"""
        fun post(context:Context,id:Int,title:String,text:String){val manager=context.getSystemService(NotificationManager::class.java);manager.createNotificationChannel(NotificationChannel("tool-reminders","工具提醒",NotificationManager.IMPORTANCE_DEFAULT));manager.notify(id,NotificationCompat.Builder(context,"tool-reminders").setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).build())}
    }
}
internal object CalendarRowSnapshot {
    fun matches(saved: String, current: JsonObject?): Boolean =
        current != null && Json.parseToJsonElement(saved) == current
}

internal object SystemPhoneNumbers {
    private val allowed = Regex("[0-9+*# -]{1,32}")

    fun valid(number: String): Boolean = allowed.matches(number) && number.any { it in '0'..'9' }

    fun smsRecipients(numbers: String): String? = numbers.split(',', ';')
        .takeIf { recipients -> recipients.all(::valid) }
        ?.joinToString(";") { it.trim() }
}

internal object SmsCodeFilter {
    // The explicit Script property is accepted by both Android ICU and JVM regex engines.
    private const val WORD_CHAR = "[\\p{script=Latin}\\p{Nd}_]"
    private val keyword = Regex(
        "验证码|校验码|动态码|确认码|动态密码|短信码|(?<!$WORD_CHAR)(?:verification\\s+code|code|otp|passcode)(?!$WORD_CHAR)",
        RegexOption.IGNORE_CASE,
    )
    private val standalone = Regex("(?<!$WORD_CHAR)[0-9]{4,8}(?!$WORD_CHAR)")
    private val decimalOrGroupedAmount = Regex("[0-9]+(?:,[0-9]{3})+(?:\\.[0-9]+)?|[0-9]+\\.[0-9]+")
    private val formattedPhone = Regex("(?<![0-9])\\+?(?:\\([0-9]{2,4}\\)[ -]?)?[0-9]+(?:[ -][0-9]+)+")

    fun isVerificationCode(body: String): Boolean {
        val normalized = java.text.Normalizer.normalize(body, java.text.Normalizer.Form.NFKC)
        // 取件码不是验证码关键词。先遮掉金额和带分隔符的电话，再找独立数字。
        if (!keyword.containsMatchIn(normalized)) return false
        val withoutPhones = formattedPhone.replace(normalized) {
            if (it.value.count { char -> char in '0'..'9' } >= 9) " " else it.value
        }
        return standalone.containsMatchIn(decimalOrGroupedAmount.replace(withoutPhones, " "))
    }
}

class ToolAlarmReceiver:BroadcastReceiver(){override fun onReceive(context:Context,intent:Intent){runCatching{SystemTools.post(context,intent.getIntExtra("id",1001),intent.getStringExtra("title")?:"Further AI Harness",intent.getStringExtra("text").orEmpty())}}}
