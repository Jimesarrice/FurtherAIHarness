package dev.aiharness.device

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.print.PrintManager
import android.util.Patterns
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.location.LocationManagerCompat
import androidx.core.os.CancellationSignal
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.BuildConfig
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

@Singleton
class OfficeSystemTools @Inject constructor(
    @ApplicationContext private val context: Context,
    private val capabilities: CapabilityBroker,
) {
    private val documents = OfficeDocumentAccess(context, capabilities)
    private val notifications = OfficeNotificationAccess(context)

    fun definitions(fs: SafeFileSystem): List<ToolDefinition> = buildList {
        add(tool("print_document", "在前台打开系统打印界面，接受工作目录或已授权路径的 PDF（doc_export 可先导出 PDF）；由用户选打印机或另存，不代表已打印。", PATH, 1) { a ->
            val source = inputFile(fs, a)
            require(source.extension.equals("pdf", true) && source.length() > 0) { "仅接受非空 PDF 文件" }
            val snapshot = stageOfficeFile(source, context.cacheDir)
            var handedOff = false
            try {
                val adapter = OfficePdfPrintAdapter.prepare(context, snapshot, source.name)
                withContext(Dispatchers.Main) {
                    val activity = capabilities.requireForegroundActivity()
                    val manager = activity.getSystemService(PrintManager::class.java) ?: error("系统打印不可用")
                    check(manager.print(source.name, adapter, null) != null) { "系统未接受打印界面请求" }
                    handedOff = true
                }
                ToolResult("已请求系统打印界面；由用户确认，未验证是否打印。")
            } finally {
                if (!handedOff) snapshot.delete()
            }
        })
        add(tool("saf_pick", "打开系统文档选择器，由用户选单个文件；成功时返回可供 saf_read 使用的持久只读 document_id。不会枚举整个目录。", PICK, 0) { a ->
            documents.pick(a.string("mime", 127, "*/*").also { requireMime(it, allowWildcard = true) })
        })
        add(tool("saf_read", "把之前从 saf_pick 获得的 document_id 复制到工作区的新 path（最多 32 MiB，不覆盖）；不接收任意 URI。", READ, 1) { a ->
            val path = a.string("path", 4096)
            requireLocalPath(path)
            documents.copyToWorkspace(a.string("document_id", 36), fs, path)
        })
        add(tool("saf_write", "将已授权 path 文件（最多 32 MiB）另存为系统选择器中新建的文档。可指定建议 name 和 mime；不接受目标 URI，不持久授予写权限。选网盘时由提供方处理同步。", SAVE, 1) { a ->
            val source = inputFile(fs, a)
            val name = a.string("name", 255, source.name)
            require(name.isNotBlank() && name !in setOf(".", "..") && name.none { it.isISOControl() || it in "/\\:" }) { "name 必须是单个文件名" }
            val mime = a.string("mime", 127, mimeFor(source))
            requireMime(mime)
            documents.save(source, name, mime)
        })
        add(tool("map_open", "用 geo: 请求前台地图应用，接受 latitude/longitude 坐标对或纯地点 query（可同时提供）；不接受 URL，不访问设备定位。", MAP, 1) { a ->
            launch(mapIntent(a), "已向系统请求打开地图；未验证目标应用是否显示。")
        })
        add(tool("location_get", "在前台请求一次系统大致位置（不持续跟踪），需先授予 location 权限。结果会返回当前模型，包括在线模型。无定位时明确报错。", EMPTY, 0,
            permission = { if (capabilities.granted("location")) null else "需要先授予 location（大致位置）权限" },
        ) { _ -> currentLocation() })
        add(tool("mail_compose_intent", "打开邮件草稿界面；须给单个 to，可给 subject、body 和一个已授权附件 path（最多 32 MiB）。附件只临时授予选中的邮件应用读取权限。不会发送邮件。", MAIL, 1) { a ->
            composeMail(fs, a)
        })
        if (BuildConfig.SIDELOAD) {
            add(tool("notification_listen_query", "仅查询用户白名单中指定 package 的活动通知数量。需侧载版、手动白名单和系统通知使用权；不读取标题、正文、验证码或历史。", NOTIFICATIONS, 0,
                permission = { notifications.unavailableReason() },
            ) { a ->
                val pkg = a.string("package", 255)
                val count = notifications.activeCount(pkg)
                ToolResult(buildJsonObject { put("active_count", count) }.toString())
            })
        }
    }

    private suspend fun currentLocation(): ToolResult = withContext(Dispatchers.Main) {
        val manager = context.getSystemService(LocationManager::class.java)
        check(capabilities.foreground && capabilities.granted("location")) { "应用已离开前台或定位权限已撤销" }
        check(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED,
        ) { "定位权限已撤销" }
        val result = coarseLocation(
            enabled = { manager == null || LocationManagerCompat.isLocationEnabled(manager) },
            provider = { listOf(LocationManager.NETWORK_PROVIDER, "fused").firstOrNull {
                manager != null && it in manager.allProviders && manager.isProviderEnabled(it)
            } },
        ) { provider ->
            suspendCancellableCoroutine<Location?> { continuation ->
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                LocationManagerCompat.getCurrentLocation(checkNotNull(manager), provider, signal, context.mainExecutorCompat()) {
                    continuation.resume(it)
                }
            }
        }
        val location = when (result) {
            is CoarseLocation.Fix -> result.location
            is CoarseLocation.Unavailable -> return@withContext ToolResult(context.getString(result.message), isError = true)
        }
        check(capabilities.foreground && capabilities.granted("location")) { "应用已离开前台或定位权限已撤销" }
        ToolResult(buildJsonObject {
            put("latitude", location.latitude)
            put("longitude", location.longitude)
            if (location.hasAccuracy()) put("accuracy_m", location.accuracy)
        }.toString())
    }

    private suspend fun composeMail(fs: SafeFileSystem, a: JsonObject): ToolResult {
        val to = a.string("to", 254)
        val subject = a.string("subject", 200, "")
        val body = a.string("body", 8000, "")
        require(Patterns.EMAIL_ADDRESS.matcher(to).matches() && to.none { it in "%?&#,;" }) { "to 必须是单个有效邮箱地址" }
        require(subject.none { it.isISOControl() }) { "subject 不允许控制字符" }
        require(body.none { it.isISOControl() && it !in "\r\n\t" }) { "body 含不支持的控制字符" }
        val target = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(to, "@")}"))
        val source = if ("path" in a) inputFile(fs, a) else null
        if (source == null) {
            target.data = Uri.parse("${target.data}?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}")
            target.putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TEXT, body)
            return launch(target, "已向系统请求打开邮件草稿；未发送邮件。")
        }
        // SENDTO has no portable attachment contract. Restrict SEND to packages that
        // handle both mailto and SEND for this MIME type; never fall back to general share.
        val send = Intent(Intent.ACTION_SEND).setType(mimeFor(source))
        val mailPackages = context.packageManager.queryIntentActivities(target, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.packageName }.distinct().filter { pkg ->
                send.setPackage(pkg).resolveActivity(context.packageManager) != null
            }
        require(mailPackages.isNotEmpty()) { "没有兼容附件的邮件应用；可尝试不带附件打开草稿" }
        val directory = File(context.cacheDir, "outgoing").apply { mkdirs() }
        directory.listFiles()?.filter { it.name.startsWith("office-mail-") && System.currentTimeMillis() - it.lastModified() > 86_400_000L }
            ?.forEach { it.delete() }
        val attachment = stageOfficeFile(source, directory, "office-mail-")
        var handedOff = false
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", attachment, source.name)
            send.putExtra(Intent.EXTRA_EMAIL, arrayOf(to)).putExtra(Intent.EXTRA_SUBJECT, subject)
                .putExtra(Intent.EXTRA_TEXT, body).putExtra(Intent.EXTRA_STREAM, uri)
            send.clipData = ClipData.newRawUri("attachment", uri)
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val mailIntents = mailPackages.map { Intent(send).setPackage(it) }
            val chooser = Intent.createChooser(mailIntents.first(), null)
                .putExtra(Intent.EXTRA_INITIAL_INTENTS, mailIntents.drop(1).take(9).toTypedArray())
            return withContext(Dispatchers.Main) {
                launchVisible(chooser)
                handedOff = true
                ToolResult("已请求打开邮件应用选择器；未发送邮件。")
            }
        } finally {
            if (!handedOff) attachment.delete()
        }
    }

    private suspend fun launch(intent: Intent, message: String) = withContext(Dispatchers.Main) {
        launchVisible(intent)
        ToolResult(message)
    }

    private fun launchVisible(intent: Intent) {
        try {
            capabilities.launchVisible(intent)
        } catch (_: ActivityNotFoundException) {
            error("INTENT_HANDLER_NOT_FOUND：没有应用可以处理此请求")
        } catch (_: SecurityException) {
            error("INTENT_SECURITY_DENIED：系统拒绝打开目标界面")
        }
    }

    private fun tool(
        name: String,
        description: String,
        schema: String,
        level: Int,
        permission: () -> String? = { null },
        execute: suspend (JsonObject) -> ToolResult,
    ): ToolDefinition {
        fun unavailable() = if (!capabilities.foreground) "FOREGROUND_REQUIRED：请先切回 Harness 前台" else permission()
        val keys = ToolArguments.parseObject(schema).getValue("properties") as JsonObject
        return ToolDefinition(ToolSchema(name, description, schema), level == 0, executor = ToolExecutor { raw ->
            withContext(Dispatchers.IO) {
                unavailable()?.let { return@withContext ToolResult(it, isError = true) }
                val args = ToolArguments.parseObject(raw)
                require(keys.keys.containsAll(args.keys)) { "含不支持的参数" }
                execute(args)
            }
        }, approvalLevel = { level }, preflight = { unavailable()?.let { ToolResult(it, isError = true) } })
    }

    companion object {
        internal val names = setOf("print_document", "saf_pick", "saf_read", "saf_write", "map_open", "location_get", "mail_compose_intent", "notification_listen_query")

        private const val EMPTY = """{"type":"object","properties":{},"additionalProperties":false}"""
        private const val PATH = """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"],"additionalProperties":false}"""
        private const val PICK = """{"type":"object","properties":{"mime":{"type":"string","default":"*/*"}},"additionalProperties":false}"""
        private const val READ = """{"type":"object","properties":{"document_id":{"type":"string"},"path":{"type":"string"}},"required":["document_id","path"],"additionalProperties":false}"""
        private const val SAVE = """{"type":"object","properties":{"path":{"type":"string"},"name":{"type":"string"},"mime":{"type":"string"}},"required":["path"],"additionalProperties":false}"""
        private const val MAP = """{"type":"object","properties":{"latitude":{"type":"number","minimum":-90,"maximum":90},"longitude":{"type":"number","minimum":-180,"maximum":180},"query":{"type":"string","maxLength":200}},"additionalProperties":false}"""
        private const val MAIL = """{"type":"object","properties":{"to":{"type":"string","format":"email"},"subject":{"type":"string","maxLength":200},"body":{"type":"string","maxLength":8000},"path":{"type":"string"}},"required":["to"],"additionalProperties":false}"""
        private const val NOTIFICATIONS = """{"type":"object","properties":{"package":{"type":"string"}},"required":["package"],"additionalProperties":false}"""

        internal fun mapIntent(a: JsonObject): Intent {
            fun coordinate(key: String, bound: Double): Double {
                val raw = a[key] as? JsonPrimitive
                return requireNotNull(raw?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it in -bound..bound }) {
                    "$key 必须是范围内的数字"
                }
            }
            val query = a.string("query", 200, "").trim()
            require(query.none { it.isISOControl() || it == '\\' } && !query.startsWith("//") && !URI_SCHEME.containsMatchIn(query)) {
                "query 必须是地点文字，不接受 URL 或 URI"
            }
            val hasCoordinates = "latitude" in a || "longitude" in a
            require(hasCoordinates || query.isNotEmpty()) { "请提供坐标对或地点 query" }
            val point = if (hasCoordinates) "${coordinate("latitude", 90.0)},${coordinate("longitude", 180.0)}" else "0,0"
            return Intent(Intent.ACTION_VIEW, Uri.parse("geo:$point" + if (query.isEmpty()) "" else "?q=${Uri.encode(query)}"))
        }
    }
}

internal const val OFFICE_FILE_LIMIT = 32L * 1024 * 1024
private val URI_SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
private val MIME_TYPE = Regex("[A-Za-z0-9][A-Za-z0-9!#\$&^_.+-]*/[A-Za-z0-9][A-Za-z0-9!#\$&^_.+-]*")
private fun requireMime(value: String, allowWildcard: Boolean = false) {
    require(MIME_TYPE.matches(value) || allowWildcard && (value == "*/*" || value.endsWith("/*") && MIME_TYPE.matches(value.dropLast(1) + "x"))) {
        "无效 MIME 类型"
    }
}

private fun JsonObject.string(key: String, max: Int, default: String? = null): String {
    val value = if (key !in this) default else (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return requireNotNull(value?.takeIf { it.length <= max && '\u0000' !in it }) { "$key 必须是字符串，最多 $max 字符" }
}

private fun requireLocalPath(path: String) {
    require(path.isNotBlank() && path.none { it.isISOControl() || it == '\\' } && !path.startsWith("//") &&
        !URI_SCHEME.containsMatchIn(path) && (!path.startsWith('/') || File(path).isAbsolute)) {
        "path 必须是已授权的本地文件路径，不接受 URL 或 URI"
    }
}

private fun inputFile(fs: SafeFileSystem, a: JsonObject): File {
    val path = a.string("path", 4096)
    requireLocalPath(path)
    return fs.resolve(path).also {
        require(it.isFile && it.canRead() && it.length() <= OFFICE_FILE_LIMIT) { "需要可读取的普通文件（最多 32 MiB）" }
    }
}

private fun mimeFor(file: File): String = android.webkit.MimeTypeMap.getSingleton()
    .getMimeTypeFromExtension(file.extension.lowercase(java.util.Locale.ROOT)) ?: "application/octet-stream"

private fun Context.mainExecutorCompat() = androidx.core.content.ContextCompat.getMainExecutor(this)
