package dev.aiharness.device

import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import kotlin.time.TimeSource

internal class ImageOcrTool(private val fs: SafeFileSystem, private val ocr: LocalOcr) {
    val definition = ToolDefinition(
        ToolSchema("image_ocr", "只读识别工作区图片文字；返回行号、置信度、像素坐标、引擎及耗时。仅设备端，不上传，不发起外部应用。", """{"type":"object","required":["path"],"properties":{"path":{"type":"string"},"ocr_engine":{"type":"string","enum":["auto","paddle","mlkit"]}},"additionalProperties":false}"""),
        true, false, ToolExecutor { raw ->
            withContext(Dispatchers.IO) {
                try {
                    val args = ToolArguments.parseObject(raw)
                    require(args.keys.all { it == "path" || it == "ocr_engine" }) { "OCR_INVALID_ARGUMENTS" }
                    val path = (args["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: throw OcrEngineException("OCR_WORKSPACE_IMAGE_REQUIRED")
                    val requested = args.ocrEngine()
                    val file = try { fs.resolveOcrImage(path) } catch (e: IllegalArgumentException) {
                        throw OcrEngineException("OCR_WORKSPACE_IMAGE_REQUIRED", e)
                    }
                    val start = TimeSource.Monotonic.markNow()
                    ocr.workspaceImage(file, requested) { image, result ->
                        ToolResult(ocrJson(result, requested, image.width, image.height, start.elapsedNow().inWholeMilliseconds),
                            localSources = setOf(LocalContentSource.SENSITIVE_TEXT))
                    }
                } catch (e: OcrEngineException) {
                    ToolResult(buildJsonObject { put("error_code", e.code) }.toString(), isError = true)
                }
            }
        },
    )
}

internal fun JsonObject.ocrEngine(): String = if ("ocr_engine" !in this) "auto" else
    (get("ocr_engine") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it in setOf("auto", "mlkit", "paddle") }
        ?: throw OcrEngineException("OCR_ENGINE_INVALID")

internal fun ocrJson(result: OcrRecognition, requested: String, width: Int, height: Int, ms: Long): String {
    val rows = mutableListOf<JsonObject>()
    var remaining = 48 * 1024
    for ((i, line) in result.lines.withIndex()) {
        if (i >= 300 || line.text.length > remaining) break
        val row = buildJsonObject {
            put("line", i + 1)
            put("text", line.text)
            put("confidence", line.confidence?.let(::JsonPrimitive) ?: JsonNull)
            put("points", line.box?.let { box -> buildJsonArray {
                box.points.forEach { p -> add(buildJsonArray { add(JsonPrimitive(p.x)); add(JsonPrimitive(p.y)) }) }
            } } ?: JsonNull)
        }
        remaining -= row.toString().toByteArray(Charsets.UTF_8).size + 1
        if (remaining < 0) break
        rows += row
    }
    return buildJsonObject {
        put("requested_engine", requested)
        put("ocr_route", result.route)
        put("fallback", result.fallback)
        put("reason_code", result.reasonCode?.let(::JsonPrimitive) ?: JsonNull)
        put("width", width); put("height", height); put("coordinate_space", "oriented_image_pixels")
        put("elapsed_ms", ms)
        put("lines", JsonArray(rows))
        put("truncated", result.truncated || rows.size < result.lines.size)
    }.toString()
}

internal class DocumentOcrRoutes(private val requested: String) {
    private data class Page(val page: Int?, val route: String, val reason: String?, val truncated: Boolean)
    private val pages = mutableListOf<Page>()
    var error: String? = null
    fun reset() { pages.clear(); error = null }
    fun page(index: Int?, result: OcrRecognition) { pages += Page(index, result.route, result.reasonCode, result.truncated) }
    fun route(): String = pages.map { it.route }.distinct().let { if (it.size > 1) "mixed" else it.firstOrNull() ?: "none" }
    fun metadata() = buildJsonObject {
        put("ocr_requested_engine", requested)
        put("ocr_fallback", pages.any { it.reason != null })
        error?.let { put("ocr_error_code", it) }
        put("ocr_pages", buildJsonArray {
            pages.forEach { item -> add(buildJsonObject {
                item.page?.let { put("page", it) }; put("route", item.route)
                item.reason?.let { put("reason_code", it) }
                if (item.truncated) put("truncated", true)
            }) }
        })
    }
}
