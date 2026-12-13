package dev.aiharness.device

import android.content.Context
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.ui.R
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

internal object DevelopmentDiagnostics {
    data class Copy(val message: String, val action: String)

    private fun resource(code: String): Int = when (code) {
        "UNKNOWN" -> R.string.diag_unknown
        "APK_TOOLCHAIN_ASSETS_MISSING" -> R.string.diag_apk_toolchain_assets_missing
        "APK_TOOLCHAIN_PREPARE_FAILED" -> R.string.diag_apk_toolchain_prepare_failed
        "APK_TOOLCHAIN_PROBE_FAILED" -> R.string.diag_apk_toolchain_probe_failed
        "APK_TOOLCHAIN_DISABLED", "DISABLED" -> R.string.diag_apk_toolchain_disabled
        "BUNDLED_NOT_RUNTIME_VERIFIED", "HOST_COMPATIBLE_NOT_RUNTIME_VERIFIED" -> R.string.diag_bundled_not_runtime_verified
        "READY", "HOST_COMPATIBLE_RUNTIME_VERIFIED" -> R.string.diag_ready
        "APK_DEVELOPMENT_INCOMPATIBLE" -> R.string.diag_apk_development_incompatible
        "ANDROID_API_TOO_LOW" -> R.string.diag_android_api_too_low
        "ARM64_REQUIRED" -> R.string.diag_arm64_required
        "UNSUPPORTED_PAGE_SIZE" -> R.string.diag_unsupported_page_size
        "D_TOOLCHAIN_UNAVAILABLE_IN_DISTRIBUTION" -> R.string.diag_d_toolchain_unavailable_in_distribution
        "APK_TOOLCHAIN_RUNTIME_INCOMPATIBLE", "HEAP_POINTER_TAGGING" -> R.string.diag_apk_toolchain_runtime_incompatible
        "APK_TOOLCHAIN_UPDATE_REQUIRED" -> R.string.diag_apk_toolchain_update_required
        "TOOLCHAIN_TIMEOUT" -> R.string.diag_toolchain_timeout
        "STAGE_RESOURCES_COMPILE", "STAGE_RESOURCES_LINK" -> R.string.diag_stage_resources_compile
        "STAGE_JAVAC", "STAGE_TEST_COMPILE" -> R.string.diag_stage_javac
        "STAGE_LOGIC_TESTS" -> R.string.diag_stage_logic_tests
        "STAGE_D8" -> R.string.diag_stage_d8
        "STAGE_PACKAGE_ALIGN" -> R.string.diag_stage_package_align
        "STAGE_CREATE_PROJECT_SIGNING_KEY", "STAGE_SIGN", "STAGE_VERIFY_SIGNATURE" -> R.string.diag_stage_create_project_signing_key
        "SOURCE_ARCHIVE_INVALID", "PROJECT_ZIP_PATH" -> R.string.diag_source_archive_invalid
        "PROJECT_SIZE_LIMIT" -> R.string.diag_project_size_limit
        "RESERVED_PACKAGE", "PACKAGE_INVALID_OR_RESERVED" -> R.string.diag_reserved_package
        "SOURCE_JAVA_REQUIRED" -> R.string.diag_source_java_required
        "TEST_MAIN_REQUIRED", "NO_LOGIC_TESTS" -> R.string.diag_test_main_required
        "APK_PROJECT_SIGNING_MIGRATION_REQUIRED", "SIGNING_PASSWORD_MISSING" -> R.string.diag_apk_project_signing_migration_required
        "SIGNING_ARCHIVE_INVALID", "SIGNING_ARCHIVE_SIZE", "SIGNING_PASSWORD_INVALID", "SIGNING_ARCHIVE_PAIR_MISSING", "MIGRATION_KEY_VALIDATION_FAILED" -> R.string.diag_signing_archive_invalid
        "LEGACY_TOOLCHAIN_SIGNER_MISMATCH" -> R.string.diag_legacy_toolchain_signer_mismatch
        "SIGNING_EXPORT_PIPE_MISSING" -> R.string.diag_signing_export_pipe_missing
        "SIGNING_IMPORT_CONFLICT" -> R.string.diag_signing_import_conflict
        "APK_PARSE_FAILED", "MANIFEST_PACKAGE_MISMATCH", "ARTIFACT_CONTENT_INVALID", "EMBEDDED_ARTIFACT_INVALID", "EMBEDDED_ARTIFACT_URI_INVALID", "ARTIFACT_HASH_MISMATCH", "SOURCE_CHANGED_REBUILD_REQUIRED", "APK_CHANGED_REBUILD_REQUIRED" -> R.string.diag_apk_parse_failed
        "PROJECT_EXISTS", "PROJECT_WORKSPACE_CONFLICT" -> R.string.diag_project_exists
        "PROJECT_NAME_INVALID", "PROJECT_PATH_INVALID", "PROJECT_WORKSPACE_PATH_INVALID", "PROJECT_WORKSPACE_SYMLINK_REJECTED", "PROJECT_SYMLINK_REJECTED" -> R.string.diag_project_name_invalid
        "PROJECT_STORAGE_PERMISSION_REQUIRED" -> R.string.diag_project_storage_permission_required
        "PROJECT_COPY_VERIFY_FAILED", "PROJECT_CHANGED_DURING_COPY" -> R.string.diag_project_copy_verify_failed
        "BUILD_OUTPUT_READ_ONLY" -> R.string.diag_build_output_read_only
        "PROJECT_OP_INVALID", "DEVELOPMENT_PREPARE_ACTION_INVALID" -> R.string.diag_project_op_invalid
        "GENERATED_APP_NOT_INSTALLED_OR_NOT_LAUNCHABLE" -> R.string.diag_generated_app_not_installed_or_not_launchable
        "TERMUX_NOT_AUTHORIZED" -> R.string.diag_termux_not_authorized
        "TERMUX_NOT_INSTALLED", "NOT_INSTALLED" -> R.string.diag_termux_not_installed
        "TERMUX_PERMISSION_REQUIRED" -> R.string.diag_termux_permission_required
        "TERMUX_DISPATCH_FAILED" -> R.string.diag_termux_dispatch_failed
        "TERMUX_TIMEOUT_MISSING" -> R.string.diag_termux_timeout_missing
        "TERMUX_RUN_ID_INVALID", "TERMUX_RUN_NOT_FOUND" -> R.string.diag_termux_run_id_invalid
        "TERMUX_JOURNAL_VERIFY_FAILED" -> R.string.diag_termux_journal_verify_failed
        "TERMUX_NOT_RUNNING", "TERMUX_CANCEL_UNKNOWN", "TERMUX_CANCEL_ID_MISMATCH", "TERMUX_CANCEL_FAILED" -> R.string.diag_termux_not_running
        "TERMUX_ARGUMENT_LIMIT" -> R.string.diag_termux_argument_limit
        "TERMUX_TIMEOUT_INVALID" -> R.string.diag_termux_timeout_invalid
        "TERMUX_COMMAND_TIMEOUT" -> R.string.diag_termux_command_timeout
        "TERMUX_COMMAND_FAILED" -> R.string.diag_termux_command_failed
        "TERMUX_PATH_INVALID", "TERMUX_EXECUTABLE_PATH" -> R.string.diag_termux_path_invalid
        "TERMUX_TOO_MANY_PENDING" -> R.string.diag_termux_too_many_pending
        "TERMUX_APK_INVALID", "TERMUX_PACKAGE_INVALID", "DOWNLOAD_SHA256_MISMATCH" -> R.string.diag_termux_apk_invalid
        "DOWNLOAD_EMPTY", "DOWNLOAD_TRUNCATED", "DOWNLOAD_ALL_SOURCES_FAILED", "DOWNLOAD_HTTP" -> R.string.diag_download_empty
        "DOWNLOAD_TOO_LARGE" -> R.string.diag_download_too_large
        "DOWNLOAD_UNKNOWN_PACKAGE", "DOWNLOAD_MANIFEST_INVALID", "DOWNLOAD_MANIFEST_NOT_LOADED", "DOWNLOAD_FALLBACK_REQUIRES_PINNED_HASH", "TOOLCHAIN_RELEASE_NOT_PUBLISHED" -> R.string.diag_download_unknown_package
        "DOWNLOAD_TRANSPORT_REJECTED", "DOWNLOAD_REDIRECT_MISSING", "DOWNLOAD_HTTPS_DOWNGRADE_REJECTED", "DOWNLOAD_TOO_MANY_REDIRECTS" -> R.string.diag_download_transport_rejected
        "TERMUX_INSTALLED" -> R.string.diag_termux_installed
        "TERMUX_AUTHORIZED" -> R.string.diag_termux_authorized
        "TERMUX_PERMISSION_GRANTED" -> R.string.diag_termux_permission_granted
        "TERMUX_BRIDGE_UNVERIFIED" -> R.string.diag_termux_bridge_unverified
        "RESULT_OK" -> R.string.diag_result_ok
        else -> R.string.diag_unknown
    }

    fun copy(context: Context, code: String): Copy {
        val res = resource(if (httpCode.matches(code)) "DOWNLOAD_HTTP" else code)
        val text = context.getString(res)
        val message = text.substringBefore('\n')
        return Copy(if (res == R.string.diag_unknown) "$code · $message" else message, text.substringAfter('\n'))
    }

    fun decorate(context: Context, result: JsonObject, fallback: String = "UNKNOWN"): JsonObject {
        val compatibility = result["compatibility"] as? JsonObject
        val reasons = (compatibility?.get("reasons") as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
        val stages = (result["stages"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val failed = stages.firstOrNull { it["exit"]?.jsonPrimitive?.intOrNull?.let { exit -> exit != 0 } == true }
        val stage = result.s("stage").ifBlank { failed?.s("name").orEmpty() }
        val code = result.s("code").ifBlank { result.s("error_code") }.ifBlank {
            val rawCode = codeIn(result.s("error"))
            when {
                failed?.get("exit")?.jsonPrimitive?.intOrNull == 124 -> "TOOLCHAIN_TIMEOUT"
                stage.isNotBlank() -> "STAGE_${stage.uppercase(java.util.Locale.ROOT)}"
                rawCode != null -> rawCode
                else -> fallback
            }
        }
        val copy = copy(context, code)
        return JsonObject(result + buildJsonObject {
            put("code", code)
            put("message", copy.message)
            put("action", if (reasons.isEmpty()) copy.action else reasons.joinToString(" ") { copy(context, it).action })
            if (stage.isNotBlank()) put("stage", stage)
        })
    }

    fun failure(context: Context, code: String, detail: String = ""): ToolResult = asError(decorate(context, buildJsonObject {
        put("ok", false)
        put("code", code)
        if (detail.isNotBlank()) put("detail", detail)
    }))

    fun failure(context: Context, error: Exception): ToolResult {
        if (error is CancellationException) throw error
        val detail = error.message.orEmpty()
        val parsed = runCatching { Json.parseToJsonElement(detail).jsonObject }.getOrNull()
        return if (parsed?.s("state") == "APK_DEVELOPMENT_INCOMPATIBLE") {
            asError(decorate(context, buildJsonObject {
                put("ok", false); put("stop_development", true); put("compatibility", parsed)
            }, "APK_DEVELOPMENT_INCOMPATIBLE"))
        } else failure(context, codeIn(detail) ?: "UNKNOWN", detail.ifBlank { error.javaClass.simpleName })
    }

    fun localizeError(context: Context, result: ToolResult): ToolResult {
        val parsed = runCatching { Json.parseToJsonElement(result.content).jsonObject }.getOrNull()
        if (parsed == null) return failure(context, codeIn(result.content) ?: "UNKNOWN", result.content)
        val localized = decorate(context, parsed)
        return result.copy(content = localized.toString(), terminalMessage = if (result.terminalMessage != null) {
            terminalCopy(localized)
        } else asError(localized).terminalMessage)
    }

    fun asError(result: JsonObject) = ToolResult(result.toString(), isError = true,
        terminalMessage = if (result["stop_development"]?.jsonPrimitive?.booleanOrNull == true) terminalCopy(result) else null)

    private fun terminalCopy(result: JsonObject) = "${result.s("message")} ${result.s("action")}".trim()

    fun codeIn(detail: String): String? = codePrefix.find(detail.trim())?.value
    private val codePrefix = Regex("""^[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+(?=[:：\s]|$)""")
    private val httpCode = Regex("DOWNLOAD_HTTP_[0-9]{3}")
}
