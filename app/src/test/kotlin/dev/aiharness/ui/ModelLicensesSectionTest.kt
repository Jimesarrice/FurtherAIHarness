package dev.aiharness.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.ui.settings.AboutSettings
import dev.aiharness.ui.settings.ModelLicensesSection
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ModelLicensesSectionTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test @Config(qualifiers = "+zh-rCN")
    fun chineseIncludesTheRequiredCredit() = assertLicenses("模型源自 FunASR / SenseVoiceSmall，版权方为阿里巴巴集团", "FunASR 模型开源协议 v1.1")

    @Test @Config(qualifiers = "+en-rUS")
    fun englishIncludesTheOriginalModelAndLicense() = assertLicenses("Copyright Alibaba Group.", "FunASR Model Open Source License v1.1")

    @Test @Config(qualifiers = "+zh-rCN")
    fun aboutSettingsIncludesTheSenseVoiceAttribution() {
        compose.setContent {
            AiHarnessTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AboutSettings() }
            }
        }
        compose.onNodeWithText("原权利人").assertExists()
        compose.onNodeWithText("Jimes（@Jimesarrice）").assertExists()
        compose.onNodeWithText("github.com/Jimesarrice/FurtherAIHarness").assertExists()
        compose.onNodeWithText("Apache License 2.0 及项目附加条款").assertExists()
        compose.onNodeWithTag("model-license-sensevoice").assertDoesNotExist()
        compose.onNodeWithTag("library-license-opencv").assertExists()
        compose.onNodeWithTag("model-licenses-toggle").performScrollTo().performClick()
        compose.onNodeWithText("模型源自 FunASR / SenseVoiceSmall，版权方为阿里巴巴集团", substring = true)
            .performScrollTo().assertIsDisplayed()
    }

    private fun assertLicenses(credit: String, license: String) {
        compose.setContent {
            AiHarnessTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ModelLicensesSection() }
            }
        }
        val toggle = compose.onNodeWithTag("model-licenses-toggle")
        compose.onNodeWithTag("model-license-sensevoice").assertDoesNotExist()
        toggle.performClick()
        for (model in listOf("sensevoice", "gemma3n", "zipformer", "silero", "qwen", "qwen35", "qwen3tts", "bge", "ppocr", "qwen-image21")) {
            compose.onNodeWithTag("model-license-$model").assertExists()
        }
        for (library in listOf("qwenimage21", "mnn", "opencv", "sherpa-onnx", "onnxruntime", "llama-ggml", "pdfbox", "angus-mail")) {
            compose.onNodeWithTag("library-license-$library").assertExists()
        }
        compose.onNodeWithText(credit, substring = true).assertExists()
        compose.onNodeWithText(license, substring = true).assertExists()
        compose.onNodeWithText("https://modelscope.cn/models/iic/SenseVoiceSmall", substring = true).assertExists()
        toggle.performClick()
        compose.onNodeWithTag("model-license-sensevoice").assertDoesNotExist()
    }
}
