package dev.aiharness.feature.providers

import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.engine.cloud.DeepSeekApi
import java.io.File

data class SearchResultUi(
    val title: String,
    val url: String,
    val snippet: String,
    val summary: String,
    val content: String,
    val siteName: String?,
    val date: String?,
    val score: Double?,
    val authority: Int?,
)

data class FetchedPageUi(val title: String, val content: String)

data class DsFileUi(
    val id: String,
    val filename: String,
    val bytes: Long,
    val purpose: String,
)

data class PickedFileUi(val name: String, val bytes: Long, val file: File)

data class DeepSeekToolsState(
    val loading: Boolean = true,
    val provider: ProviderEntity? = null,
    val balance: DeepSeekBalanceUi? = null,
    val files: List<DsFileUi> = emptyList(),
    val filesLoading: Boolean = false,
    val error: String? = null,

    val searchQuery: String = "",
    val searchCount: String = "8",
    val needContent: Boolean = false,
    val searching: Boolean = false,
    val searchResults: List<SearchResultUi> = emptyList(),
    val searchAnswer: String? = null,
    val summarizing: Boolean = false,
    val searchError: String? = null,

    val fetchUrl: String = "",
    val fetching: Boolean = false,
    val fetchedPage: FetchedPageUi? = null,
    val fetchError: String? = null,

    val pickedFile: PickedFileUi? = null,
    val richLayout: Boolean = false,
    val uploading: Boolean = false,
    val uploadedFileId: String? = null,
    val question: String = "",
    val analyzing: Boolean = false,
    val analysisAnswer: String? = null,
    val analysisError: String? = null,
    val ocrLoading: Boolean = false,
    val ocrPages: List<String> = emptyList(),
) {
    val isDeepSeek: Boolean get() = provider != null
}

fun DeepSeekApi.SearchResult.toUi(): SearchResultUi = SearchResultUi(
    title = title,
    url = url,
    snippet = snippet,
    summary = summary,
    content = content,
    siteName = siteName,
    date = date,
    score = rerankScore,
    authority = authority,
)

fun DeepSeekApi.FileInfo.toUi(): DsFileUi = DsFileUi(
    id = id,
    filename = filename,
    bytes = bytes,
    purpose = purpose,
)
