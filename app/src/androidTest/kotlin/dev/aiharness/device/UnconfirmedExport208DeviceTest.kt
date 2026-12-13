package dev.aiharness.device

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.BuildConfig
import dev.aiharness.agent.FileNamespace
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.feature.workspace.SimpleDocxWriter
import dev.aiharness.ui.settings.StorageManagementScreen
import dev.aiharness.ui.settings.StorageManagementViewModel
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in manual acceptance. The operator uses the real storage composable, not a mock dialog. */
@RunWith(AndroidJUnit4::class)
class UnconfirmedExport208DeviceTest {
    @Test fun manualPendingExportDisposal() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("fixture208") == "manual")
        val instrument = InstrumentationRegistry.getInstrumentation()
        val host = instrument.targetContext
        check(BuildConfig.DEBUG && !BuildConfig.SIDELOAD && host.packageName == HOST) {
            "20.8 requires the isolated PlayDebug fixture host ($HOST)"
        }
        val scratch = Files.createTempDirectory(host.cacheDir.canonicalFile.toPath(), "fixture-208-").toFile()
        try {
            val sandbox = FixtureContext(host, scratch)
            val capabilities = CapabilityBroker(sandbox)
            check(!capabilities.granted("files"))
            val projects = ApkProjectWorkspace(sandbox, capabilities)
            val audit = ToolAuditStore(sandbox)
            try {
                val fixture = Fixture(File(sandbox.filesDir, "agent-files"))
                val commands = LinkedBlockingQueue<Step>()
                var step by mutableStateOf(Step.INJECT)
                var screen by mutableStateOf<StorageManagementViewModel?>(null)
                var waiting by mutableStateOf(false)
                fun reopen() {
                    screen = StorageManagementViewModel(StorageManagement(sandbox, AppStorageUsage(sandbox), projects, audit))
                }
                ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                    scenario.onActivity { activity ->
                        reopen()
                        activity.setContent {
                            AiHarnessTheme {
                                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                                    Text("20.8 · 仅合成数据", Modifier.padding(12.dp))
                                    val storage = screen
                                    if (storage != null) {
                                        Button(onClick = { screen = null }) { Text("返回 20.8 夹具") }
                                        Box(Modifier.weight(1f)) {
                                            // Disable other navigation routes: they do not belong to this isolated test.
                                            StorageManagementScreen(onNavigate = {}, viewModel = storage)
                                        }
                                    } else {
                                        Text(step.status, Modifier.padding(12.dp))
                                        if (step != Step.INJECT) {
                                            Button(enabled = !waiting, onClick = ::reopen) { Text("重开存储页") }
                                        }
                                        Button(enabled = !waiting, onClick = { waiting = true; commands.add(step) }) {
                                            Text(step.action)
                                        }
                                        if (step != Step.FINISH) {
                                            Button(enabled = !waiting, onClick = { waiting = true; commands.add(Step.ABORT) }) {
                                                Text("停止点验（不通过）")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    var expected = Step.INJECT
                    while (true) {
                        val next = commands.poll(10, TimeUnit.MINUTES) ?: error("20.8 operator step timed out: $expected")
                        check(next != Step.ABORT) { "20.8 stopped by operator; no pass recorded" }
                        check(next == expected)
                        when (next) {
                            Step.INJECT -> { fixture.inject(); expected = Step.CANCEL }
                            Step.CANCEL -> { fixture.verifyCancel(); expected = Step.DISCARD }
                            Step.DISCARD -> { fixture.verifyDiscard(); expected = Step.RETRY }
                            Step.RETRY -> { fixture.retry(); expected = Step.FINISH }
                            Step.FINISH -> break
                            Step.ABORT -> error("unreachable")
                        }
                        instrument.runOnMainSync { step = expected; waiting = false }
                    }
                }
            } finally {
                audit.close()
            }
        } finally {
            // Files.walk does not follow links. Remove only this invocation's fresh temp tree.
            Files.walk(scratch.toPath()).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    private enum class Step(val status: String, val action: String) {
        INJECT("先查看空存储页，再注入。", "注入发布中断"),
        CANCEL("中断已注入。重开存储页，打开确认框后先取消。", "核对取消后的文件"),
        DISCARD("取消核对通过。重开存储页，再确认丢弃。", "核对丢弃后的文件"),
        RETRY("丢弃核对通过。", "重新导出合成文档"),
        FINISH("重新导出通过。可重开存储页查看新导出，完成后结束。", "结束并清理本次合成目录"),
        ABORT("", ""),
    }

    private class Fixture(private val root: File) {
        private val dirs = File(root, ".tool-state")
        private val stages = File(dirs, "managed-stage")
        private val ledger = File(dirs, "managed-exports")
        private val managed = File(root, "exports/managed")
        private val fs = SafeFileSystem(root)
        private val bytes = SimpleDocxWriter.write("# 20.8\n\nSynthetic export fixture.")
        private lateinit var destination: File
        private lateinit var receipt: File
        private lateinit var stage: File
        private lateinit var candidate: File
        private lateinit var trash: FileOperations.TrashEntry
        private lateinit var baseline: Map<String, String>
        private lateinit var kept: Map<String, String>

        fun inject() {
            val normal = androidFileOperations(fs)
            val marker = normal.publishDocumentExport("20.8-trash-marker", "docx", SimpleDocxWriter.write("Synthetic trash marker."))
            val result = normal.trashWorkspaceItem(normal.workspaceDeletePage().items.single())
            check(!result.isError) { result.content }
            trash = normal.trashEntries().single()
            check(trash.target == marker.path && trash.canPurge)

            var injectionCount = 0
            val interrupted = object : FileNamespace by AndroidFileNamespace {
                override fun move(source: FileNamespace.Parent, name: String, stamp: String,
                    target: FileNamespace.Parent, newName: String): FileNamespace.Outcome {
                    check(++injectionCount == 1 && source.directory == stages && target.directory == managed)
                    candidate = source.entry(name)
                    val id = candidate.nameWithoutExtension
                    check(name == "$id.candidate" && newName == "20.8-interrupted-$id.docx")
                    stage = File(stages, "$id.part")
                    receipt = File(ledger, "$id.json")
                    destination = target.entry(newName)
                    val record = Json.parseToJsonElement(receipt.readText()).jsonObject
                    check(record.getValue("phase").jsonPrimitive.content == "MOVING" &&
                        record.getValue("name").jsonPrimitive.content == newName)
                    check(absent(target, newName) && stamp(source, name) == stamp && !Files.isSameFile(stage.toPath(), candidate.toPath()))
                    check(sha256(stage.readBytes()) == sha256(bytes) && sha256(candidate.readBytes()) == sha256(bytes))
                    // The durable receipt is already committed. Do not attempt the native rename.
                    return FileNamespace.Outcome.UNCERTAIN
                }
            }
            val failure = runCatching { FileOperations(fs, interrupted).publishDocumentExport("20.8-interrupted", "docx", bytes) }.exceptionOrNull()
            check(injectionCount == 1 && failure is IOException && failure.message == "FILE_NAMESPACE_OUTCOME_UNCERTAIN") { "Unexpected injection result: $failure" }

            val independent = SimpleDocxWriter.write("Synthetic independent file at the intended destination.")
            check(sha256(independent) != sha256(bytes))
            Files.newOutputStream(destination.toPath(), CREATE_NEW, WRITE).use { it.write(independent) }
            FileChannel.open(destination.toPath(), WRITE, NOFOLLOW_LINKS).use { it.force(true) }
            AndroidFileNamespace.sync(AndroidFileNamespace.bind(managed))
            verifyPending()
            check(androidFileOperations(fs).trashEntries() == listOf(trash))
            baseline = snapshot()
            kept = baseline - setOf(relative(receipt), relative(stage), relative(candidate))
            check(kept.keys.containsAll(listOf(relative(destination), ".tool-state/trash/${trash.token}", ".tool-state/undo/${trash.token}.json")))
            log("BASELINE_MOVING", baseline)
        }

        fun verifyCancel() {
            verifyPending()
            compare("AFTER_CANCEL", baseline)
        }

        fun verifyDiscard() {
            val page = androidFileOperations(fs).workspaceDeletePage()
            check(page.pendingExports.isEmpty() && page.items.isEmpty())
            check(Files.notExists(receipt.toPath(), NOFOLLOW_LINKS) && Files.notExists(stage.toPath(), NOFOLLOW_LINKS) &&
                Files.notExists(candidate.toPath(), NOFOLLOW_LINKS))
            compare("AFTER_DISCARD", kept)
        }

        fun retry() {
            val normal = androidFileOperations(fs)
            val output = normal.publishDocumentExport("20.8-interrupted", "docx", bytes)
            check(output.parentFile == managed && output != destination)
            val page = normal.workspaceDeletePage()
            check(page.pendingExports.isEmpty() && page.items.single().path == relative(output))
            val id = output.nameWithoutExtension.removePrefix("20.8-interrupted-")
            val newReceipt = File(ledger, "$id.json")
            val record = Json.parseToJsonElement(newReceipt.readText()).jsonObject
            check(record.getValue("phase").jsonPrimitive.content == "PUBLISHED")
            compare("AFTER_RETRY", kept + mapOf(relative(output) to sha256(bytes), relative(newReceipt) to sha256(newReceipt.readBytes())))
        }

        private fun verifyPending() {
            val page = androidFileOperations(fs).workspaceDeletePage()
            val pending = page.pendingExports.single()
            check(page.items.isEmpty() && pending.path == relative(destination) && pending.bytes == bytes.size.toLong())
        }

        private fun compare(label: String, expected: Map<String, String>) {
            val actual = snapshot()
            log(label, actual)
            check(actual == expected && androidFileOperations(fs).trashEntries() == listOf(trash)) { "$label: workspace or trash changed unexpectedly" }
        }

        private fun relative(file: File) = file.relativeTo(root).invariantSeparatorsPath

        private fun snapshot(): Map<String, String> = Files.walk(root.toPath()).use { paths ->
            buildMap {
                paths.forEach { path ->
                    if (!Files.isDirectory(path, NOFOLLOW_LINKS)) {
                        check(Files.isRegularFile(path, NOFOLLOW_LINKS))
                        put(relative(path.toFile()), sha256(path.toFile().readBytes()))
                    }
                }
            }
        }

        private fun log(label: String, files: Map<String, String>) {
            files.toSortedMap().forEach { (path, hash) -> Log.i(TAG, "$label sha256=$hash path=$path") }
        }
    }

    private class FixtureContext(base: Context, private val scratch: File) : ContextWrapper(base) {
        private fun directory(name: String) = File(scratch, name).apply {
            check(mkdir() || Files.isDirectory(toPath(), NOFOLLOW_LINKS))
        }
        override fun getApplicationContext(): Context = this
        override fun getDataDir() = scratch
        override fun getFilesDir() = directory("files")
        override fun getCacheDir() = directory("cache")
        override fun getCodeCacheDir() = directory("code_cache")
        override fun getNoBackupFilesDir() = directory("no_backup")
        override fun getExternalFilesDir(type: String?): File? = null
        override fun getExternalCacheDir(): File? = null
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            check(name == "apk-project-workspace")
            // Used only by the constructor; the Play flavor cannot query shared project storage.
            return super.getSharedPreferences("fixture208-unused-project-config", mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): Nothing =
            error("20.8 must not open databases")
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?): Nothing = error("20.8 must not open databases")
    }

    private companion object {
        const val HOST = "com.ruijiewl.furtherharness.play.fixture208"
        const val TAG = "AIH-FIXTURE-208"
        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
