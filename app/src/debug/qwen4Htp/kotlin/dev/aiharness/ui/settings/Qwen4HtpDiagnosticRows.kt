package dev.aiharness.ui.settings

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.aiharness.BuildConfig
import dev.aiharness.core.ui.components.ActionRow
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.InfoRow
import dev.aiharness.engine.bmoe.BmoeServerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
interface Qwen4HtpDiagnosticEntryPoint {
    fun bmoeManager(): BmoeServerManager
}

/** Compiled only in the fixed isolated sideload debug overlay. No exported component. */
@Composable
internal fun Qwen4HtpDiagnosticRows() {
    if (!BuildConfig.DEBUG || !BuildConfig.SIDELOAD) return
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var active by remember { mutableStateOf<Job?>(null) }
    var report by remember { mutableStateOf("") }
    GroupedSection("Qwen4 HTP0 单次诊断", "固定合成请求，仅走本机回环，不读取聊天。分别报告算子证据和探针是否正常结束。") {
        row {
            ActionRow(title = if (active == null) "运行一次 HTP0 探针" else "取消诊断", tag = "qwen4-htp-manual-diagnostic", onClick = {
                val job = active
                if (job != null) job.cancel()
                else {
                    report = "正在核验双片和诊断环境…"
                    active = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            val manager = EntryPointAccessors.fromApplication(context, Qwen4HtpDiagnosticEntryPoint::class.java).bmoeManager()
                            report = manager.runQwen4HtpDiagnostic()
                        } catch (e: CancellationException) {
                            report = "诊断已取消；若已采到证据，以本地报告为准。"
                            throw e
                        } catch (_: Exception) {
                            report = "诊断未能完成；没有可显示的结果。"
                        } finally { active = null }
                    }
                    active?.start()
                }
            })
        }
        if (report.isNotEmpty()) row { InfoRow("本地诊断结果", report) }
    }
}
