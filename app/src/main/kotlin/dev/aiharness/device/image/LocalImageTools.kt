package dev.aiharness.device.image

import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.ChatMedia
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.engine.image.*
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal class LocalImageTools(
    private val fs: SafeFileSystem,
    private val label: (Boolean) -> String,
    private val explain: (ImageError) -> String,
    private val execute: suspend (ImageRequest) -> Pair<ImageJob, File>,
) {
    val definitions = listOf(definition(false), definition(true))

    private fun definition(edit: Boolean): ToolDefinition = ToolDefinition(
        ToolSchema(if (edit) EDIT else GENERATE, label(edit), schema(edit)),
        isReadOnly = false,
        executor = ToolExecutor { raw ->
            try {
                val request = try {
                    withContext(Dispatchers.IO) { request(raw, edit) }
                } catch (_: IllegalArgumentException) {
                    throw ImageFailure(ImageError.INVALID_ARGUMENTS)
                }
                val (job, output) = execute(request)
                if (job.state != JobState.COMPLETED || !output.isFile) error(job.error ?: ImageError.INFERENCE_FAILED)
                else ToolResult(buildJsonObject {
                    put("job_id", job.id); put("route", "local"); put("path", output.path)
                    put("seed", job.seed); put("steps", job.steps)
                    job.dimensions?.let { put("width", it.width); put("height", it.height) }
                }.toString(), media = listOf(ChatMedia(output.path, "image/png")),
                    localSources = setOf(LocalContentSource.MEDIA, LocalContentSource.FILE_PATH))
            } catch (failure: ImageFailure) {
                error(failure.code)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error(ImageError.INFERENCE_FAILED)
            }
        },
        approvalLevel = { 1 },
        approvalSummary = { label(edit) },
    )

    private fun error(code: ImageError) = ToolResult(buildJsonObject {
        put("error_code", code.name); put("message", explain(code))
    }.toString(), isError = true)

    private fun request(raw: String, edit: Boolean): ImageRequest {
        val args = ToolArguments.objectOrNull(raw) ?: throw ImageFailure(ImageError.INVALID_ARGUMENTS)
        val keys = setOf("prompt", "ratio", "tier", "steps", "seed", "turbo") + if (edit) setOf("references") else emptySet()
        require(args.keys.all { it in keys })
        fun text(key: String, default: String) = if (key !in args) default else
            (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw ImageFailure(ImageError.INVALID_ARGUMENTS)
        fun int(key: String): Int? = if (key !in args) null else
            (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: throw ImageFailure(ImageError.INVALID_ARGUMENTS)
        val steps = int("steps")
        val turbo = if ("turbo" !in args) steps == 6 else
            (args["turbo"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: throw ImageFailure(ImageError.INVALID_ARGUMENTS)
        val references = if (!edit) emptyList() else {
            val list = args["references"] as? JsonArray ?: throw ImageFailure(ImageError.INVALID_ARGUMENTS)
            require(list.size in 1..2)
            list.map {
                val path = (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content
                    ?: throw ImageFailure(ImageError.INVALID_ARGUMENTS)
                fs.requireLocalImage(path).path
            }
        }
        return ImageRequest.parse(text("prompt", ""), text("ratio", if (edit) "reference" else "1:1"),
            text("tier", "tiny"), steps, int("seed"), turbo, references)
    }

    companion object {
        const val GENERATE = "image_generate_local"
        const val EDIT = "image_edit_local"
        val names = setOf(GENERATE, EDIT)

        private fun schema(edit: Boolean): String {
            val ratios = if (edit) "\"reference\"" else "\"1:1\",\"4:3\",\"3:4\",\"3:2\",\"2:3\",\"16:9\",\"9:16\""
            val pico = if (edit) "" else ",\"pico\""
            val requiredRefs = if (edit) ",\"references\"" else ""
            val refs = if (edit) """, "references":{"type":"array","minItems":1,"maxItems":2,"items":{"type":"string"}}""" else ""
            return """{"type":"object","required":["prompt"$requiredRefs],"additionalProperties":false,"properties":{
                "prompt":{"type":"string","minLength":1,"maxLength":4000},"ratio":{"type":"string","enum":[$ratios]},
                "tier":{"type":"string","enum":["standard","fast","tiny"$pico]},"steps":{"type":"integer","minimum":1,"maximum":50},
                "seed":{"type":"integer","minimum":0,"maximum":2147483647},"turbo":{"type":"boolean"}$refs}}"""
        }
    }
}

internal fun SafeFileSystem.requireLocalImage(path: String): File {
    val file = try { SafeFileSystem(workspace).resolve(path) } catch (_: Exception) { throw ImageFailure(ImageError.WORKSPACE_IMAGE_REQUIRED) }
    if (!file.isFile || file.length() !in 1..32L * 1024 * 1024 ||
        file.extension.lowercase() !in setOf("png", "jpg", "jpeg", "webp")) throw ImageFailure(ImageError.WORKSPACE_IMAGE_REQUIRED)
    return file
}
