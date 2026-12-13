package dev.aiharness.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.SpeechAssets.ModelPack

@Composable
internal fun OcrSettingsSection(assets: SpeechAssets, onNavigate: (String) -> Unit, openImages: () -> Unit) {
    val ready = speechPackReady(assets, ModelPack.OCR)
    GroupedSection(stringResource(R.string.settings_ocr_title), stringResource(R.string.ocr_footer)) {
        row { NavRow(stringResource(R.string.ocr_pick), onClick = openImages) }
        row { ModelDownloadLink(ModelPack.OCR.target, onNavigate, ready = ready) }
    }
}
