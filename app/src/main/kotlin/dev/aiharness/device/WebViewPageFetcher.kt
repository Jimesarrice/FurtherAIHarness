package dev.aiharness.device

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener

/**
 * 无头 WebView 页面读取：只服务模型侧搜索代理，不暴露用户界面。
 *
 * 每个 URL 新建一次性 WebView，加载完成读 `body.innerText` 后立即销毁；
 * 关闭文件/content 访问、混合内容与图片，降低攻击面与流量。
 */
@Singleton
class WebViewPageFetcher @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetchText(url: String, timeoutMs: Long = 15_000): String? = withContext(Dispatchers.Main) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return@withContext null
        val view = WebView(context)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            blockNetworkImage = true
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        val text = try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { continuation ->
                    var resumed = false
                    view.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest,
                        ): Boolean {
                            val target = request.url.toString()
                            return !(target.startsWith("http://") || target.startsWith("https://"))
                        }

                        override fun onPageFinished(finished: WebView, pageUrl: String?) {
                            if (resumed || !continuation.isActive) return
                            resumed = true
                            finished.evaluateJavascript(
                                "(function(){return document.body?document.body.innerText:'';})()",
                            ) { raw ->
                                if (continuation.isActive) continuation.resume(decodeJsString(raw))
                            }
                        }
                    }
                    view.loadUrl(url)
                }
            }
        } finally {
            // Cancellation handlers can run off Main; cleanup belongs to this Main context.
            view.stopLoading()
            view.destroy()
        }
        val cleaned = text?.trim()?.takeIf { it.length >= 40 }
        android.util.Log.i("AIH-SEARCH", "webview url=$url chars=${cleaned?.length ?: 0}")
        cleaned
    }

    private fun decodeJsString(raw: String?): String = runCatching {
        JSONTokener(raw ?: "").nextValue() as? String
    }.getOrNull().orEmpty()
}
