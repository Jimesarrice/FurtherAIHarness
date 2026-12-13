package dev.aiharness.feature.providers

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.engine.cloud.DeepSeekApi
import dev.aiharness.engine.cloud.DeepSeekSupport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class DeepSeekToolsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: ProvidersStore,
    private val api: DeepSeekApi,
) : ViewModel() {

    private val _state = MutableStateFlow(DeepSeekToolsState())
    val state: StateFlow<DeepSeekToolsState> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(loading = true, error = null) }
            val providers = store.observeProviders().first()
            val provider = providers.firstOrNull {
                DeepSeekSupport.isDeepSeek(it.baseUrl) && !store.apiKeyFor(it).isNullOrBlank()
            }
            if (provider == null) {
                _state.update {
                    it.copy(
                        loading = false,
                        provider = null,
                        error = "未找到已配置 API Key 的 DeepSeek 官方供应商",
                    )
                }
                return@launch
            }
            _state.update { it.copy(loading = false, provider = provider) }
            refreshBalance()
            refreshFiles()
        }
    }

    fun refreshBalance() {
        val provider = _state.value.provider ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { api.balance(provider.baseUrl, keyOf(provider) ?: return@launch) }
                .onSuccess { b -> _state.update { it.copy(balance = b.toUi()) } }
                .onFailure { t -> _state.update { it.copy(error = messageOf(t)) } }
        }
    }

    fun refreshFiles() {
        val provider = _state.value.provider ?: return
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(filesLoading = true) }
            runCatching { api.listFiles(provider.baseUrl, keyOf(provider) ?: return@launch) }
                .onSuccess { files -> _state.update { it.copy(filesLoading = false, files = files.map { f -> f.toUi() }) } }
                .onFailure { t -> _state.update { it.copy(filesLoading = false, error = messageOf(t)) } }
        }
    }

    fun deleteFile(id: String) {
        val provider = _state.value.provider ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { api.deleteFile(provider.baseUrl, keyOf(provider) ?: return@launch, id) }
                .onSuccess { refreshFiles() }
                .onFailure { t -> _state.update { it.copy(error = messageOf(t)) } }
        }
    }

    // ── 搜索 / 抓取 ────────────────────────────────────────────────────────

    fun updateSearchQuery(value: String) = _state.update { it.copy(searchQuery = value, searchError = null) }

    fun updateSearchCount(value: String) = _state.update { it.copy(searchCount = value) }

    fun setNeedContent(value: Boolean) = _state.update { it.copy(needContent = value) }

    fun search() {
        val provider = _state.value.provider ?: return
        val query = _state.value.searchQuery.trim()
        if (query.isEmpty()) {
            _state.update { it.copy(searchError = "请输入搜索词") }
            return
        }
        val count = _state.value.searchCount.toIntOrNull()?.coerceIn(1, 50) ?: 8
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(searching = true, searchError = null, searchAnswer = null) }
            runCatching {
                api.search(provider.baseUrl, keyOf(provider) ?: return@launch, query, count, _state.value.needContent)
            }.onSuccess { results ->
                _state.update { it.copy(searching = false, searchResults = results.map { r -> r.toUi() }) }
            }.onFailure { t ->
                _state.update { it.copy(searching = false, searchError = messageOf(t)) }
            }
        }
    }

    fun summarizeSearch() {
        val provider = _state.value.provider ?: return
        val results = _state.value.searchResults
        if (results.isEmpty()) {
            _state.update { it.copy(searchError = "请先搜索") }
            return
        }
        val contextText = results.take(6).joinToString("\n\n") { r ->
            buildString {
                append(r.title).append("\n").append(r.url).append("\n")
                append(r.summary.ifBlank { r.snippet })
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(summarizing = true, searchError = null) }
            runCatching {
                api.chatWithSearch(
                    provider.baseUrl,
                    keyOf(provider) ?: return@launch,
                    _state.value.searchQuery,
                    contextText,
                )
            }.onSuccess { answer ->
                _state.update { it.copy(summarizing = false, searchAnswer = answer) }
            }.onFailure { t ->
                _state.update { it.copy(summarizing = false, searchError = messageOf(t)) }
            }
        }
    }

    fun updateFetchUrl(value: String) = _state.update { it.copy(fetchUrl = value, fetchError = null) }

    fun fetch(url: String = _state.value.fetchUrl) {
        val provider = _state.value.provider ?: return
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            _state.update { it.copy(fetchError = "请输入 http/https URL") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(fetching = true, fetchError = null, fetchedPage = null) }
            runCatching { api.fetch(provider.baseUrl, keyOf(provider) ?: return@launch, url) }
                .onSuccess { page ->
                    _state.update {
                        it.copy(fetching = false, fetchUrl = url, fetchedPage = FetchedPageUi(page.title, page.content))
                    }
                }
                .onFailure { t -> _state.update { it.copy(fetching = false, fetchError = messageOf(t)) } }
        }
    }

    // ── 文件分析 ───────────────────────────────────────────────────────────

    fun pickFile(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { copyToCache(uri) }
                .onSuccess { picked ->
                    _state.value.pickedFile?.file?.delete()
                    _state.update {
                        it.copy(
                            pickedFile = picked,
                            uploadedFileId = null,
                            analysisAnswer = null,
                            analysisError = null,
                            ocrPages = emptyList(),
                        )
                    }
                }
                .onFailure { t -> _state.update { it.copy(analysisError = messageOf(t)) } }
        }
    }

    fun setRichLayout(value: Boolean) = _state.update { it.copy(richLayout = value) }

    fun updateQuestion(value: String) = _state.update { it.copy(question = value, analysisError = null) }

    fun uploadAndAnalyze() {
        val provider = _state.value.provider ?: return
        val picked = _state.value.pickedFile ?: run {
            _state.update { it.copy(analysisError = "请先选择文件") }
            return
        }
        val question = _state.value.question.trim()
        if (question.isEmpty()) {
            _state.update { it.copy(analysisError = "请输入问题") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(uploading = true, analysisError = null, analysisAnswer = null) }
            val key = keyOf(provider) ?: return@launch
            runCatching {
                val purpose = purposeFor(picked.name)
                val uploaded = api.uploadFile(provider.baseUrl, key, picked.file, purpose)
                _state.update { it.copy(uploadedFileId = uploaded.id) }
                api.chatWithFile(provider.baseUrl, key, uploaded.id, question)
            }.onSuccess { answer ->
                _state.update { it.copy(uploading = false, analyzing = false, analysisAnswer = answer) }
                refreshFiles()
            }.onFailure { t ->
                _state.update { it.copy(uploading = false, analyzing = false, analysisError = messageOf(t)) }
            }
        }
    }

    fun extractText() {
        val provider = _state.value.provider ?: return
        val picked = _state.value.pickedFile ?: run {
            _state.update { it.copy(analysisError = "请先选择文件") }
            return
        }
        val ext = picked.name.substringAfterLast('.', "").lowercase()
        val images = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "tiff")
        val documents = setOf("pdf", "doc", "docx", "ppt", "pptx")
        if (ext !in images && ext !in documents) {
            _state.update { it.copy(analysisError = "OCR 仅支持 PDF、Word、PowerPoint 与图片") }
            return
        }
        val purpose = if (_state.value.richLayout) DeepSeekApi.PURPOSE_RICH else DeepSeekApi.PURPOSE_TEXT
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(ocrLoading = true, analysisError = null, ocrPages = emptyList()) }
            runCatching { api.ocr(provider.baseUrl, keyOf(provider) ?: return@launch, picked.file, purpose) }
                .onSuccess { result ->
                    _state.update {
                        it.copy(
                            ocrLoading = false,
                            ocrPages = result.pages.map { p -> p.text },
                        )
                    }
                }
                .onFailure { t -> _state.update { it.copy(ocrLoading = false, analysisError = messageOf(t)) } }
        }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    private suspend fun keyOf(provider: dev.aiharness.core.data.db.ProviderEntity): String? =
        store.apiKeyFor(provider)

    private fun purposeFor(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "pdf", "doc", "docx", "ppt", "pptx" ->
                if (_state.value.richLayout) DeepSeekApi.PURPOSE_RICH else DeepSeekApi.PURPOSE_TEXT
            else -> DeepSeekApi.PURPOSE_USER_DATA
        }
    }

    private fun copyToCache(uri: Uri): PickedFileUi {
        val resolver = context.contentResolver
        val display = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: "upload.bin"
        val safe = display.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_").take(120)
        val target = File(context.cacheDir, "ds-${System.currentTimeMillis()}-$safe")
        resolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        } ?: error("无法读取所选文件")
        return PickedFileUi(display, target.length(), target)
    }

    private fun messageOf(t: Throwable): String =
        (t as? DeepSeekApi.ApiException)?.message ?: t.message ?: t.javaClass.simpleName
}
