package dev.aiharness.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.R
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppProgressBar
import dev.aiharness.core.ui.components.ConfirmationHapticEffect
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.MediaProviderDocs
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener

@HiltViewModel
class MediaProviderDocsViewModel @Inject constructor(val docs: MediaProviderDocs) : ViewModel()

@Composable
internal fun MediaProviderDocsDialog(sessionId: String?, viewModel: MediaProviderDocsViewModel = hiltViewModel()) {
    val request by viewModel.docs.request.collectAsStateWithLifecycle()
    DisposableEffect(viewModel) {
        viewModel.docs.uiAttached = true
        onDispose {
            viewModel.docs.uiAttached = false
            viewModel.docs.request.value?.let { viewModel.docs.respond(it.id, null) }
        }
    }
    val pending = request?.takeIf { it.sessionId == sessionId } ?: return
    ConfirmationHapticEffect(pending.id)
    key(pending.id) {
        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(pending.id) { keyboard?.hide() }
        DocumentPanel(pending.url) { viewModel.docs.respond(pending.id, it) }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun DocumentPanel(url: String, finish: (String?) -> Unit) {
    var view by remember { mutableStateOf<WebView?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf<String?>(null) }
    var extracting by remember { mutableStateOf(false) }
    var extractionError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    MediaProviderDocsContent(
        host = java.net.URI(url).host,
        preview = text,
        loading = loading,
        extracting = extracting,
        pageError = error,
        extractionError = extractionError,
        hasBrowser = view != null,
        onCancel = { finish(null) },
        onReturnToDocument = { text = null },
        onConfirmImport = { finish(text) },
        onReload = { view?.reload() },
        onPreview = preview@{
            val browser = view ?: return@preview
            extracting = true
            extractionError = null
            scope.launch {
                try {
                    val document = withTimeoutOrNull(8_000) {
                        var captured = ""
                        while (view === browser && captured.length < 40) {
                            if (MediaProviderDocs.sameOrigin(url, browser.url)) {
                                captured = MediaProviderDocs.cleanText(browser.readDocument())
                            }
                            if (captured.length < 40) delay(400)
                        }
                        captured.takeIf { it.length >= 40 }
                    }
                    if (view === browser && MediaProviderDocs.sameOrigin(url, browser.url) && document != null) {
                        text = document
                    } else {
                        extractionError = resources.getString(R.string.media_provider_docs_read_error)
                    }
                } finally {
                    extracting = false
                }
            }
        },
    ) { modifier ->
        AndroidView(
            modifier = modifier,
            factory = { context ->
                WebView(context).apply {
                    view = this
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = false
                        allowContentAccess = false
                        javaScriptCanOpenWindowsAutomatically = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    }
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                            request.isForMainFrame && !MediaProviderDocs.sameOrigin(url, request.url.toString())

                        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                            loading = true
                            error = null
                        }

                        override fun onPageFinished(view: WebView, url: String?) { loading = false }

                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                            if (request.isForMainFrame) {
                                error = context.getString(R.string.media_provider_docs_http_error, response.statusCode)
                            }
                        }

                        override fun onReceivedError(view: WebView, request: WebResourceRequest, failure: WebResourceError) {
                            if (request.isForMainFrame) error = context.getString(R.string.media_provider_docs_load_error)
                        }
                    }
                    loadUrl(url)
                }
            },
            onRelease = { released ->
                if (view === released) view = null
                released.stopLoading()
                released.destroy()
            },
        )
    }
}

@Composable
internal fun MediaProviderDocsContent(
    host: String,
    preview: String?,
    loading: Boolean,
    extracting: Boolean,
    pageError: String?,
    extractionError: String?,
    hasBrowser: Boolean,
    onCancel: () -> Unit,
    onReturnToDocument: () -> Unit,
    onConfirmImport: () -> Unit,
    onReload: () -> Unit,
    onPreview: () -> Unit,
    document: @Composable (Modifier) -> Unit,
) {
    val colors = AppTheme.extendedColors
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
            color = MaterialTheme.colorScheme.surface,
            contentColor = colors.label,
        ) {
            BoxWithConstraints(Modifier.fillMaxSize().padding(Tokens.spaceLg)) {
                val browseHeaderMaxHeight = maxHeight / 3
                val actionsMaxHeight = maxHeight / 2
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                    if (preview != null) {
                        Column(
                            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                                .testTag("media-docs-preview-body"),
                            verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
                        ) {
                            DocumentHeader(host)
                            Text(
                                stringResource(R.string.media_provider_docs_privacy_hint),
                                style = AppType.Subhead,
                                color = colors.secondaryLabel,
                            )
                            HorizontalDivider(color = colors.separator)
                            Text(preview, style = AppType.Body)
                        }
                    } else {
                        Column(
                            Modifier.fillMaxWidth().heightIn(max = browseHeaderMaxHeight).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                        ) {
                            DocumentHeader(host)
                            if (loading) AppProgressBar(progress = null)
                            pageError?.let { Text(it, style = AppType.Subhead, color = MaterialTheme.colorScheme.error) }
                            extractionError?.let { Text(it, style = AppType.Subhead, color = MaterialTheme.colorScheme.error) }
                        }
                        document(Modifier.fillMaxWidth().weight(1f))
                    }
                    HorizontalDivider(color = colors.separator)
                    FlowRow(
                        Modifier.fillMaxWidth().heightIn(max = actionsMaxHeight).verticalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
                    ) {
                        AppButton(stringResource(CoreR.string.ds_cancel), onCancel, AppButtonStyle.Plain, tag = "media-docs-cancel")
                        if (preview != null) {
                            AppButton(
                                stringResource(R.string.media_provider_docs_return), onReturnToDocument,
                                AppButtonStyle.Plain, tag = "media-docs-return",
                            )
                            AppButton(
                                stringResource(R.string.media_provider_docs_confirm), onConfirmImport,
                                AppButtonStyle.Filled, tag = "media-docs-confirm",
                            )
                        } else {
                            if (pageError != null) AppButton(
                                stringResource(R.string.media_provider_docs_reload), onReload,
                                AppButtonStyle.Plain, tag = "media-docs-reload",
                            )
                            AppButton(
                                stringResource(if (extracting) R.string.media_provider_docs_reading else R.string.media_provider_docs_preview),
                                onPreview,
                                AppButtonStyle.Filled,
                                enabled = !loading && !extracting && pageError == null && hasBrowser,
                                tag = "media-docs-preview",
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DocumentHeader(host: String) {
    Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
        Text(stringResource(R.string.media_provider_docs_title), Modifier.semantics { heading() }, style = AppType.Title2)
        Text(host, style = AppType.Footnote, color = AppTheme.extendedColors.secondaryLabel)
    }
}

private suspend fun WebView.readDocument(): String = suspendCancellableCoroutine { continuation ->
    evaluateJavascript(EXTRACT) { raw ->
        if (continuation.isActive) {
            continuation.resume(runCatching { JSONTokener(raw.orEmpty()).nextValue() as? String }.getOrNull().orEmpty())
        }
    }
}

private val EXTRACT = """(function () {
    var selectors = ['.vp-doc', '#VPContent article', 'main article', 'article', 'main', '[role="main"]'];
    for (var index = 0; index < selectors.length; index++) {
        var article = document.querySelector(selectors[index]);
        var text = article ? (article.innerText || '').trim() : '';
        if (text.length >= 100) return text.slice(0, ${MediaProviderDocs.MAX_TEXT});
    }
    return document.body ? (document.body.innerText || '').slice(0, ${MediaProviderDocs.MAX_TEXT}) : '';
})()"""
