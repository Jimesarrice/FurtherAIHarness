package dev.aiharness.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.aiharness.R
import dev.aiharness.core.ui.R as UiR
import dev.aiharness.core.ui.components.DisclosureRow
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.InfoRow

internal data class ModelLicense(
    val id: String,
    @StringRes val name: Int,
    @StringRes val terms: Int,
    @StringRes val attribution: Int? = null,
    val upstream: String? = null,
)

internal val modelLicenses = listOf(
    ModelLicense(
        "sensevoice", R.string.sensevoice_licenses_sensevoice_name, R.string.sensevoice_licenses_sensevoice_terms,
        R.string.sensevoice_licenses_sensevoice_attribution, "https://modelscope.cn/models/iic/SenseVoiceSmall",
    ),
    ModelLicense("zipformer", R.string.sensevoice_licenses_zipformer, R.string.sensevoice_licenses_apache),
    ModelLicense("silero", R.string.sensevoice_licenses_silero, R.string.sensevoice_licenses_mit),
    ModelLicense("qwen", R.string.sensevoice_licenses_qwen, R.string.sensevoice_licenses_apache),
    ModelLicense("qwen35", R.string.licenses_qwen35_name, R.string.sensevoice_licenses_apache, upstream = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF"),
    ModelLicense("gemma3n", R.string.licenses_gemma3n_name, R.string.licenses_gemma3n_terms, upstream = "https://huggingface.co/google/gemma-3n-E4B-it"),
    ModelLicense("qwen3tts", R.string.licenses_qwen3tts_name, R.string.sensevoice_licenses_apache, upstream = "https://huggingface.co/khimaros/Qwen3-TTS-12Hz-0.6B-CustomVoice-GGUF"),
    ModelLicense("bge", R.string.licenses_bge_name, R.string.sensevoice_licenses_mit, upstream = "https://huggingface.co/Xenova/bge-small-zh-v1.5"),
    ModelLicense("ppocr", R.string.licenses_ppocr_name, R.string.sensevoice_licenses_apache, upstream = "https://modelscope.cn/models/RapidAI/RapidOCR"),
    ModelLicense("qwen-image21", UiR.string.local_image_weights, UiR.string.local_image_terms, UiR.string.local_image_attribution),
)

/** Independently mountable in the About screen. */
@Composable
internal fun ModelLicensesSection() {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.testTag("model-licenses")) {
        GroupedSection {
            row {
                DisclosureRow(stringResource(R.string.sensevoice_licenses_title), expanded, "model-licenses-toggle") {
                    expanded = it
                }
            }
            if (expanded) for (model in modelLicenses) row {
                val credit = model.attribution?.let { stringResource(it) }
                val details = listOfNotNull(credit, stringResource(model.terms), model.upstream).joinToString("\n")
                InfoRow(stringResource(model.name), details, tag = "model-license-${model.id}")
            }
        }
        GroupedSection(header = stringResource(R.string.third_party_libraries)) {
            row { InfoRow(stringResource(UiR.string.local_image_library_qwen), stringResource(R.string.sensevoice_licenses_apache), tag = "library-license-qwenimage21") }
            row { InfoRow(stringResource(UiR.string.local_image_library_mnn), stringResource(UiR.string.local_image_library_mnn_terms), tag = "library-license-mnn") }
            row { InfoRow("OpenCV", "Apache-2.0 · https://opencv.org/license/", tag = "library-license-opencv") }
            row { InfoRow("sherpa-onnx", "Apache-2.0 · https://github.com/k2-fsa/sherpa-onnx", tag = "library-license-sherpa-onnx") }
            row { InfoRow("ONNX Runtime", "MIT · https://github.com/microsoft/onnxruntime", tag = "library-license-onnxruntime") }
            row { InfoRow("llama.cpp / ggml", "MIT · https://github.com/ggml-org/llama.cpp", tag = "library-license-llama-ggml") }
            row { InfoRow("PdfBox-Android", "Apache-2.0 · https://github.com/TomRoush/PdfBox-Android", tag = "library-license-pdfbox") }
            row { InfoRow("Eclipse Angus Mail", "EPL-2.0 / GPL-2.0 + Classpath Exception · https://github.com/eclipse-ee4j/angus-mail", tag = "library-license-angus-mail") }
        }
    }
}
