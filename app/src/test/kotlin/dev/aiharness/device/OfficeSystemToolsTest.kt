package dev.aiharness.device

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.SystemClock
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintJob
import android.print.PrintManager
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import dev.aiharness.BuildConfig
import dev.aiharness.agent.ApprovalGate
import dev.aiharness.agent.ApprovalMode
import dev.aiharness.agent.Approver
import dev.aiharness.agent.PreToolDecision
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.ToolArguments
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertFailsWith
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class,
    shadows = [OfficePrintShadow::class, OfficeFileProviderPathShadow::class],
    instrumentedPackages = ["androidx.core.content"])
class OfficeSystemToolsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val broker by lazy { CapabilityBroker(app) }
    private val workspace by lazy { File(app.filesDir, "office-test").apply { mkdirs() } }
    private val fs by lazy { SafeFileSystem(workspace) }
    private val tools by lazy { OfficeSystemTools(app, broker).definitions(fs).associateBy { it.name } }
    private val controller by lazy { Robolectric.buildActivity(ComponentActivity::class.java).setup() }
    private val activity get() = controller.get()
    private val activityShadow get() = shadowOf(activity)

    @Before fun setup() {
        broker.attach(activity)
        broker.foreground = true
        OfficePrintShadow.adapter = null
    }

    @After fun teardown() { controller.close() }

    private suspend fun call(name: String, args: String = "{}"): ToolResult = kotlinx.coroutines.coroutineScope {
        val call = async { tools.getValue(name).executor.execute(args) }
        waitUntil { call.isCompleted }
        call.await()
    }

    private suspend fun waitUntil(predicate: () -> Boolean) = withTimeout(6_000) {
        while (!predicate()) {
            ShadowLooper.idleMainLooper()
            delay(5)
        }
    }

    private suspend fun picker(): ShadowActivity.IntentForResult {
        waitUntil { activityShadow.peekNextStartedActivityForResult() != null }
        return activityShadow.nextStartedActivityForResult
    }

    @Test fun registrationFlavorApprovalsAndForegroundAreConsistent() = runBlocking {
        val expected = mapOf("print_document" to 1, "saf_pick" to 0, "saf_read" to 1, "saf_write" to 1,
            "map_open" to 1, "location_get" to 0, "mail_compose_intent" to 1) +
            if (BuildConfig.SIDELOAD) mapOf("notification_listen_query" to 0) else emptyMap()
        assertEquals(expected.keys, tools.keys)
        assertTrue(SystemTools(app, broker).definitions(fs).map { it.name }.intersect(tools.keys).isEmpty())
        broker.foreground = false
        for ((name, level) in expected) {
            val tool = tools.getValue(name)
            assertEquals(name, level, tool.approvalLevel!!.invoke("{}"))
            assertEquals(name, level == 0, tool.isReadOnly)
            assertTrue(name, tool.preflight!!.invoke()!!.isError)
            assertTrue(call(name).content.contains("FOREGROUND_REQUIRED"))
        }
        broker.foreground = true
        var requests = 0
        val map = tools.getValue("map_open")
        val denied = ApprovalGate(Approver { _, _, summary ->
            requests++
            assertTrue(summary.startsWith("L1\n"))
            false
        }, mode = { ApprovalMode.MANUAL }).decide(map, """{"query":"杭州"}""")
        assertTrue(denied is PreToolDecision.Deny)
        assertEquals(1, requests)
        assertEquals(PreToolDecision.Allow, ApprovalGate(mode = { ApprovalMode.AUTOMATIC }).decide(map, "{}"))
        assertNull(activityShadow.nextStartedActivity)
        assertNull(OfficePrintShadow.adapter)
    }

    @Test fun mapRejectsUrlsAndBadCoordinatesThenRequestsOnlyGeoView() = runBlocking {
        for (bad in listOf("{}", """{"latitude":10}""", """{"latitude":91,"longitude":0}""",
            """{"latitude":"10","longitude":0}""", """{"query":"intent://untrusted"}""",
            """{"query":"https://untrusted.test"}""", """{"query":"//untrusted.test"}""",
            """{"url":"javascript:bad"}""")) {
            assertFailsWith<IllegalArgumentException>(bad) { call("map_open", bad) }
        }
        assertNull(activityShadow.nextStartedActivity)
        val result = call("map_open", """{"latitude":30.2,"longitude":120.1,"query":"西湖 & 花园"}""")
        val intent = activityShadow.nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("geo:30.2,120.1?q=${Uri.encode("西湖 & 花园")}", intent.dataString)
        assertNull(intent.component)
        assertTrue(result.content.contains("未验证"))
    }

    @Test fun approximateLocationRequiresRuntimeGrantAndDoesNotStartAnExternalIntent(): Unit = runBlocking {
        val location = tools.getValue("location_get")
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        assertTrue(location.preflight!!.invoke()!!.content.contains("location"))
        assertTrue(call("location_get").isError)
        assertArrayEquals(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), broker.permissions("location"))
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        assertNull(location.preflight!!.invoke())
        assertFailsWith<IllegalArgumentException> { call("location_get", """{"background":true}""") }
        val manager = shadowOf(app.getSystemService(LocationManager::class.java))
        manager.setLocationEnabled(true)
        manager.setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        manager.setLastKnownLocation(LocationManager.NETWORK_PROVIDER, Location(LocationManager.NETWORK_PROVIDER).apply {
            latitude = 31.0; longitude = 120.0; accuracy = 1500f
            time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        val position = ToolArguments.parseObject(call("location_get").content)
        assertEquals("31.0", position.s("latitude"))
        assertEquals("1500.0", position.s("accuracy_m"))
        assertNull(activityShadow.nextStartedActivity)
        manager.setLocationEnabled(false)
        val disabled = call("location_get")
        assertTrue(disabled.isError)
        assertEquals(app.getString(dev.aiharness.core.ui.R.string.diag_location_disabled), disabled.content)
        manager.setLocationEnabled(true)
        manager.setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)
        val unavailable = call("location_get")
        assertTrue(unavailable.isError)
        assertEquals(app.getString(dev.aiharness.core.ui.R.string.diag_location_no_provider), unavailable.content)
    }

    @Test fun mailIsDraftOnlyAndAttachmentGrantGoesThroughMailChooser() = runBlocking {
        assertFailsWith<IllegalArgumentException> { call("mail_compose_intent", """{"to":"demo@example.test?bcc=other@example.test"}""") }
        assertFailsWith<IllegalArgumentException> { call("mail_compose_intent", """{"to":"demo@example.test","subject":"bad\r\nBcc:"}""") }
        for (path in listOf("../outside.txt", "content://other/file", ".tool-state/private", "/not-authorized.txt")) {
            assertFailsWith<IllegalArgumentException> { call("mail_compose_intent", """{"to":"demo@example.test","path":"$path"}""") }
        }
        assertNull(activityShadow.nextStartedActivity)
        val result = call("mail_compose_intent", """{"to":"demo+tag@example.test","subject":"A & B","body":"one\ntwo"}""")
        val draft = activityShadow.nextStartedActivity
        assertEquals(Intent.ACTION_SENDTO, draft.action)
        assertEquals("mailto:demo%2Btag@example.test?subject=A%20%26%20B&body=one%0Atwo", draft.dataString)
        assertTrue(result.content.contains("未发送"))

        File(workspace, "fixture.txt").writeText("attachment")
        val raw = """{"to":"demo@example.test","path":"fixture.txt"}"""
        assertFailsWith<IllegalArgumentException> { call("mail_compose_intent", raw) }
        val mail = "test.fixture.mail"
        val share = "test.fixture.share"
        val pm = shadowOf(app.packageManager)
        fun handler(pkg: String) = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = pkg; name = "$pkg.Compose"; exported = true; enabled = true }
            isDefault = true
        }
        pm.addResolveInfoForIntent(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:demo@example.test")), handler(mail))
        pm.addResolveInfoForIntent(Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(mail), handler(mail))
        pm.addResolveInfoForIntent(Intent(Intent.ACTION_SEND).setType("text/plain"), handler(share))
        assertTrue(call("mail_compose_intent", raw).content.contains("未发送"))
        val chooser = activityShadow.nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val target = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals(mail, target.`package`)
        assertEquals(Intent.ACTION_SEND, target.action)
        val uri = target.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
        assertEquals("content", uri.scheme)
        assertEquals("${app.packageName}.files", uri.authority)
        assertEquals("outgoing", uri.pathSegments.first())
        assertTrue(uri.pathSegments.last().startsWith("office-mail-"))
        assertEquals("fixture.txt", uri.getQueryParameter("displayName"))
        assertFalse(app.packageManager.resolveContentProvider(uri.authority!!, 0)!!.exported)
        assertEquals(uri, target.clipData!!.getItemAt(0).uri)
        assertEquals(uri, chooser.clipData!!.getItemAt(0).uri)
        val grantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, target.flags and grantFlags)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, chooser.flags and grantFlags)
    }

    @Test fun safPickPersistsOnlyReadAndImportRejectsForgedRevokedAndUnsafeTargets() = runBlocking {
        val uri = documentUri()
        assertFailsWith<IllegalArgumentException> { call("saf_pick", """{"mime":"file://untrusted"}""") }
        assertFailsWith<IllegalArgumentException> { call("saf_read", """{"path":"a.txt","document_id":"$uri"}""") }
        val pick = async { call("saf_pick", """{"mime":"text/*"}""") }
        val request = picker()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
        assertEquals("text/*", request.intent.type)
        assertTrue(request.intent.hasCategory(Intent.CATEGORY_OPENABLE))
        assertNull(request.intent.data)
        assertEquals(0, request.intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
            Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        val id = ToolArguments.parseObject(pick.await().content).s("document_id")
        assertFalse(id.contains("content:"))
        assertTrue(app.contentResolver.persistedUriPermissions.single().isReadPermission)
        assertFalse(app.contentResolver.persistedUriPermissions.single().isWritePermission)
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream("document".toByteArray()) }
        val outside = File(workspace.parentFile, "outside.txt")
        for (path in listOf("../escape", ".tool-state/a.txt", "https://outside.test", "/unauthorized.txt", outside.invariantSeparatorsPath)) {
            assertFailsWith<IllegalArgumentException>(path) { call("saf_read", """{"path":"$path","document_id":"$id"}""") }
        }
        assertFalse(outside.exists())
        val args = """{"path":"chosen.txt","document_id":"$id"}"""
        assertFalse(call("saf_read", args).isError)
        assertEquals("document", File(workspace, "chosen.txt").readText())
        assertFailsWith<IllegalArgumentException> { call("saf_read", args) }
        app.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertFailsWith<IllegalArgumentException> { call("saf_read", args.replace("chosen.txt", "another.txt")) }
        assertFalse(File(workspace, "another.txt").exists())
    }

    @Test fun safSaveRequiresValidSourceAndFreshUserSelectionWithWriteGrant() = runBlocking {
        File(workspace, "source.txt").writeText("saved bytes")
        assertFailsWith<IllegalArgumentException> { call("saf_write", """{"path":"../outside.txt"}""") }
        assertFailsWith<IllegalArgumentException> { call("saf_write", """{"path":"source.txt","name":"sub/file"}""") }
        assertFailsWith<IllegalArgumentException> { call("saf_write", """{"path":"source.txt","uri":"file:///bad"}""") }
        assertNull(activityShadow.peekNextStartedActivityForResult())
        val uri = documentUri()
        val sink = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(uri, sink)
        val args = """{"path":"source.txt","name":"copy.txt","mime":"text/plain"}"""
        suspend fun saveWith(code: Int, intent: Intent?, inspect: (Intent) -> Unit = {}): Result<ToolResult> = kotlinx.coroutines.coroutineScope {
            val result = async { runCatching { call("saf_write", args) } }
            val selection = picker()
            inspect(selection.intent)
            activity.activityResultRegistry.dispatchResult(selection.requestCode, code, intent)
            result.await()
        }
        assertTrue(saveWith(Activity.RESULT_CANCELED, null) { assertEquals(Intent.ACTION_CREATE_DOCUMENT, it.action) }.isFailure)
        assertTrue(saveWith(Activity.RESULT_OK, Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)).isFailure)
        assertTrue(saveWith(Activity.RESULT_OK, Intent().setData(Uri.parse("file:///not-allowed")).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)).isFailure)
        assertEquals(0, sink.size())
        val result = saveWith(Activity.RESULT_OK, Intent().setData(uri).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) { intent ->
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
            assertEquals("text/plain", intent.type)
            assertEquals("copy.txt", intent.getStringExtra(Intent.EXTRA_TITLE))
            assertNull(intent.data)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }.getOrThrow()
        assertTrue(result.content.contains("未验证云端同步"))
        assertEquals("saved bytes", sink.toString("UTF-8"))
        assertTrue(app.contentResolver.persistedUriPermissions.isEmpty())
    }

    @Test fun printOnlyHandsValidatedPdfToSystemUiAndHonorsRequestedPages() = runBlocking {
        File(workspace, "broken.pdf").writeText("not a PDF")
        for (path in listOf("../outside.pdf", "file:///bad.pdf", ".tool-state/a.pdf")) {
            assertFailsWith<IllegalArgumentException> { call("print_document", """{"path":"$path"}""") }
        }
        assertTrue(runCatching { call("print_document", """{"path":"broken.pdf"}""") }.isFailure)
        assertNull(OfficePrintShadow.adapter)
        val file = File(workspace, "pages.pdf")
        PDDocument().use { doc ->
            repeat(3) { doc.addPage(PDPage().apply { rotation = it * 90 }) }
            doc.save(file)
        }
        val result = call("print_document", """{"path":"pages.pdf"}""")
        val adapter = OfficePrintShadow.adapter as OfficePdfPrintAdapter
        assertTrue(result.content.contains("未验证是否打印"))
        try {
            val output = ByteArrayOutputStream()
            val pages = adapter.write(arrayOf(PageRange(1, 1)), output) { false }
            assertArrayEquals(arrayOf(PageRange(1, 1)), pages)
            PDDocument.load(output.toByteArray()).use {
                assertEquals(1, it.numberOfPages)
                assertEquals(90, it.getPage(0).rotation)
            }
        } finally {
            adapter.onFinish()
        }
        assertTrue(file.isFile)
    }

    @Test fun notificationRequiresSideloadManualAllowlistAndSystemGrantAndReturnsOnlyCount() = runBlocking {
        val component = ComponentName(app, OfficeNotificationListener::class.java)
        val access = OfficeNotificationAccess(app)
        if (!BuildConfig.SIDELOAD) {
            assertFailsWith<PackageManager.NameNotFoundException> { app.packageManager.getServiceInfo(component, 0) }
            assertFalse(tools.containsKey("notification_listen_query"))
            return@runBlocking
        }
        val info = app.packageManager.getServiceInfo(component, 0)
        assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", info.permission)
        assertFalse(info.exported)
        assertEquals(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, access.settingsIntent().action)
        val tool = tools.getValue("notification_listen_query")
        val args = """{"package":"test.fixture.inbox"}"""
        val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
        manager.setNotificationListenerAccessGranted(component, true)
        assertTrue(tool.preflight!!.invoke()!!.content.contains("默认关闭"))
        assertTrue(call(tool.name, args).isError)
        assertFailsWith<IllegalArgumentException> { access.setPackages("content://bad") }
        access.setPackages("test.fixture.inbox")
        manager.setNotificationListenerAccessGranted(component, false)
        assertTrue(call(tool.name, args).content.contains("系统设置"))
        manager.setNotificationListenerAccessGranted(component, true)
        assertFailsWith<IllegalArgumentException> { call(tool.name, """{"package":"test.fixture.other"}""") }
        assertFailsWith<IllegalStateException> { call(tool.name, args) }
        val service = Robolectric.buildService(OfficeNotificationListener::class.java).create()
        try {
            val listener = service.get()
            listener.onListenerConnected()
            val shadow: org.robolectric.shadows.ShadowNotificationListenerService = Shadow.extract(listener)
            shadow.addActiveNotification("test.fixture.inbox", 1, Notification().apply { extras.putString(Notification.EXTRA_TEXT, "private OTP") })
            shadow.addActiveNotification("test.fixture.other", 2, Notification())
            assertEquals("""{"active_count":1}""", call(tool.name, args).content)
            access.setPackages("")
            assertTrue(call(tool.name, args).isError)
        } finally {
            service.destroy()
        }
    }

    private fun documentUri(): Uri {
        val authority = "test.fixture.documents"
        val provider = ProviderInfo().apply {
            this.authority = authority; packageName = app.packageName; name = "TestDocumentProvider"; exported = true; enabled = true
        }
        shadowOf(app.packageManager).apply {
            addOrUpdateProvider(provider)
            addIntentFilterForProvider(ComponentName(app.packageName, provider.name), IntentFilter(DocumentsContract.PROVIDER_INTERFACE))
        }
        return DocumentsContract.buildDocumentUri(authority, "selected-file")
    }
}

@Implements(PrintManager::class)
class OfficePrintShadow {
    @Implementation
    fun print(name: String, adapter: PrintDocumentAdapter, attributes: PrintAttributes?): PrintJob {
        check(name.endsWith(".pdf"))
        Companion.adapter = adapter
        return Shadow.newInstanceOf(PrintJob::class.java)
    }

    companion object { var adapter: PrintDocumentAdapter? = null }
}

// AndroidX 1.17 uses a hardcoded '/' after the canonical root. Android canonical
// paths use '/', but Robolectric on Windows gives it java.io.File paths with '\\'.
// Keep the real manifest, provider metadata, root lookup and URI construction.
@Implements(className = "androidx.core.content.FileProvider\$SimplePathStrategy", isInAndroidSdk = false)
class OfficeFileProviderPathShadow {
    @Implementation
    protected fun belongsToRoot(path: String, root: String): Boolean =
        path.trimEnd(File.separatorChar).startsWith(root.trimEnd(File.separatorChar) + File.separator)
}
