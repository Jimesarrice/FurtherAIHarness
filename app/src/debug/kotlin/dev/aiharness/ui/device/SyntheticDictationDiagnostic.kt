package dev.aiharness.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.aiharness.R
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

// Debug-only Compose test seam; the default runs both fixed in-memory checks.
internal val LocalSyntheticDictationDiagnostic = staticCompositionLocalOf<suspend () -> Boolean> {
    { runSyntheticDictationDiagnostic() }
}

internal fun LazyListScope.syntheticDictationDiagnosticItem() {
    item("synthetic-dictation-diagnostic") { SyntheticDictationDiagnosticSection() }
}

private enum class DiagnosticStatus { READY, RUNNING, PASSED, FAILED }

@Composable
private fun SyntheticDictationDiagnosticSection() {
    val runDiagnostic = LocalSyntheticDictationDiagnostic.current
    val scope = rememberCoroutineScope()
    // Keep state and job ownership with this item. Neither survives its disposal.
    var status by remember { mutableStateOf(DiagnosticStatus.READY) }
    GroupedSection(header = stringResource(R.string.synthetic_dictation_diagnostic_title)) {
        row {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
            ) {
                Text(
                    stringResource(R.string.synthetic_dictation_diagnostic_description),
                    style = AppType.Subhead,
                    color = AppTheme.extendedColors.secondaryLabel,
                )
                AppButton(
                    text = stringResource(R.string.synthetic_dictation_diagnostic_run),
                    onClick = {
                        // Also guard callbacks queued before Compose disables the button.
                        if (status != DiagnosticStatus.RUNNING) {
                            status = DiagnosticStatus.RUNNING
                            scope.launch {
                                val passed = runDiagnostic()
                                ensureActive()
                                status = if (passed) DiagnosticStatus.PASSED else DiagnosticStatus.FAILED
                            }
                        }
                    },
                    enabled = status != DiagnosticStatus.RUNNING,
                    style = AppButtonStyle.Tinted,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(
                        when (status) {
                            DiagnosticStatus.READY -> R.string.synthetic_dictation_diagnostic_ready
                            DiagnosticStatus.RUNNING -> R.string.synthetic_dictation_diagnostic_running
                            DiagnosticStatus.PASSED -> R.string.synthetic_dictation_diagnostic_passed
                            DiagnosticStatus.FAILED -> R.string.synthetic_dictation_diagnostic_failed
                        },
                    ),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = AppType.Footnote,
                    color = AppTheme.extendedColors.label,
                )
            }
        }
    }
}
