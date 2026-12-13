package dev.aiharness.device.speech

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.device.AppLocalChatModelSource
import dev.aiharness.device.MeetingFiles
import dev.aiharness.device.PcmWav
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.video.VideoAudio
import java.io.File
import java.nio.file.Files
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Recognizers receive only a snapshot of existing audio. There is no capture or cloud port. */
internal class ExistingAudioAsr(
    private val load: suspend (String) -> ShortArray,
    private val preferSenseVoice: suspend () -> Boolean,
    private val systemFile: suspend (ShortArray) -> Recognition,
    private val qwen: suspend (ShortArray) -> Recognition,
    private val senseVoice: suspend (ShortArray) -> Recognition,
    private val senseVoiceReady: suspend (withVad: Boolean) -> Boolean,
) {
    sealed interface Recognition {
        data class Text(val value: String) : Recognition
        data class Failed(val reason: String) : Recognition
    }

    val definition = ToolDefinition(
        schema = ToolSchema("asr_transcribe",
            "在设备上转写已授权的现有音频。path 为工作区音频或留存会议片段；需逐次确认。不采集麦克风、不自动上传。返回实际 route 和失败原因。",
            """{"type":"object","properties":{"path":{"type":"string","minLength":1,"maxLength":1024}},"required":["path"],"additionalProperties":false}"""),
        isReadOnly = true,
        approvalLevel = { 1 },
        requiresConfirmation = true,
        approvalSummary = { raw -> "仅在设备上转写现有音频：${checkNotNull(path(raw))}" },
        executor = ToolExecutor { raw ->
            val selected = path(raw) ?: return@ToolExecutor result(null, Recognition.Failed("invalid_arguments"))
            val pcm = try {
                load(selected)
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                return@ToolExecutor result(null, Recognition.Failed("audio_not_authorized"))
            } catch (_: Exception) {
                return@ToolExecutor result(null, Recognition.Failed("audio_unavailable_or_invalid"))
            }
            try {
                if (pcm.isEmpty()) return@ToolExecutor result(null, Recognition.Failed("empty_audio"))
                val systemFailure = if (pcm.size <= 60 * SAMPLE_RATE) {
                    when (val first = recognize(systemFile, pcm)) {
                        is Recognition.Text -> return@ToolExecutor result(SpeechInputRoute.SYSTEM_ON_DEVICE, first)
                        is Recognition.Failed -> {
                            if (first.reason !in SYSTEM_UNAVAILABLE) {
                                return@ToolExecutor result(SpeechInputRoute.SYSTEM_ON_DEVICE, first)
                            }
                            first.reason
                        }
                    }
                } else null
                if (systemFailure == null && preferSenseVoice()) {
                    return@ToolExecutor result(SpeechInputRoute.LOCAL_SENSEVOICE, recognize(senseVoice, pcm))
                }

                val primary = recognize(qwen, pcm)
                if (primary is Recognition.Failed && primary.reason in QWEN_UNAVAILABLE &&
                    senseVoiceReady(pcm.size > SenseVoiceDecoder.MAX_STREAM_SAMPLES)
                ) {
                    currentCoroutineContext().ensureActive()
                    val fallback = recognize(senseVoice, pcm)
                    return@ToolExecutor result(SpeechInputRoute.LOCAL_SENSEVOICE, fallback, systemFailure, primary.reason)
                }
                result(SpeechInputRoute.LOCAL_QWEN, primary, systemFailure)
            } finally {
                pcm.fill(0)
            }
        },
    )

    private suspend fun recognize(decode: suspend (ShortArray) -> Recognition, pcm: ShortArray): Recognition = try {
        when (val output = decode(pcm)) {
            is Recognition.Text -> if (output.value.isNotBlank()) output else Recognition.Failed("empty_result")
            is Recognition.Failed -> output
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: SecurityException) {
        Recognition.Failed("audio_not_authorized")
    } catch (_: Exception) {
        Recognition.Failed("decode_failed")
    } catch (_: LinkageError) {
        Recognition.Failed("native_unavailable")
    }

    private fun result(
        route: SpeechInputRoute?,
        outcome: Recognition,
        systemFailure: String? = null,
        qwenFailure: String? = null,
    ): ToolResult {
        val content = buildJsonObject {
            put("route", route?.name?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull)
            if (systemFailure != null) put("system_failure", systemFailure)
            if (qwenFailure != null) put("qwen_failure", qwenFailure)
            when (outcome) {
                is Recognition.Text -> put("text", outcome.value)
                is Recognition.Failed -> put("failure_reason", outcome.reason)
            }
        }
        return ToolResult(content.toString(), isError = outcome is Recognition.Failed,
            localSources = if (outcome is Recognition.Text) setOf(LocalContentSource.RECORDING) else emptySet())
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private val SYSTEM_UNAVAILABLE = setOf("system_file_only_not_guaranteed", "system_unavailable", "native_unavailable")
        private val QWEN_UNAVAILABLE = setOf("assets_not_ready", "native_unavailable", "decode_failed")

        private fun path(raw: String): String? {
            val args = ToolArguments.objectOrNull(raw) ?: return null
            if (args.keys != setOf("path")) return null
            val path = args["path"] as? JsonPrimitive ?: return null
            return path.content.takeIf { path.isString && it.isNotBlank() && it.length <= 1024 && it.none(Char::isISOControl) }
        }
    }
}

class AndroidExistingAudioAsr @Inject constructor(
    @ApplicationContext private val context: Context,
    private val assets: SpeechAssets,
    localModels: AppLocalChatModelSource,
    private val settings: SettingsStore,
    private val meetingFiles: MeetingFiles,
) {
    private val qwen = Qwen3AsrShortDecoder(assets, localModels)
    private val senseVoice = SenseVoiceDecoder(assets, localModels)

    fun definition(fs: SafeFileSystem): ToolDefinition = ExistingAudioAsr(
        load = { path -> load(fs, path) },
        preferSenseVoice = { settings.settings.first().defaultDictationRoute.route == SpeechInputRoute.LOCAL_SENSEVOICE },
        // EXTRA_AUDIO_SOURCE is advisory: an unsupported recognizer may open the mic.
        // Android has no portable capability check that guarantees file-only behavior.
        systemFile = { ExistingAudioAsr.Recognition.Failed("system_file_only_not_guaranteed") },
        qwen = { pcm ->
            decodeParts(pcm, Qwen3AsrShortDecoder.MAX_SAMPLES) { part ->
                when (val decoded = qwen.decode(part, ExistingAudioAsr.SAMPLE_RATE, 1)) {
                    is Qwen3AsrShortDecoder.Result.Success -> ExistingAudioAsr.Recognition.Text(decoded.text)
                    is Qwen3AsrShortDecoder.Result.Failure -> ExistingAudioAsr.Recognition.Failed(decoded.reason.name.lowercase())
                }
            }
        },
        senseVoice = { pcm ->
            decodeParts(pcm, SenseVoiceDecoder.MAX_INPUT_SAMPLES) { part ->
                try { ExistingAudioAsr.Recognition.Text(senseVoice.dictation(part)) }
                catch (_: SenseVoiceDecoder.AssetsMissing) { ExistingAudioAsr.Recognition.Failed("sensevoice_assets_not_ready") }
                catch (_: SenseVoiceDecoder.Busy) { ExistingAudioAsr.Recognition.Failed("local_inference_busy") }
            }
        },
        senseVoiceReady = assets::senseVoiceReady,
    ).definition

    private suspend fun decodeParts(pcm: ShortArray, max: Int, decode: suspend (ShortArray) -> ExistingAudioAsr.Recognition): ExistingAudioAsr.Recognition {
        if (pcm.size <= max) return decode(pcm)
        val text = mutableListOf<String>()
        for (start in pcm.indices step max) {
            val part = pcm.copyOfRange(start, minOf(start + max, pcm.size))
            when (val out = try { decode(part) } finally { part.fill(0) }) {
                is ExistingAudioAsr.Recognition.Text -> if (out.value.isNotBlank()) text += out.value
                is ExistingAudioAsr.Recognition.Failed -> if (out.reason != "empty_result") return out
            }
        }
        return ExistingAudioAsr.Recognition.Text(text.joinToString("\n"))
    }

    private suspend fun load(fs: SafeFileSystem, path: String): ShortArray = withContext(Dispatchers.IO) {
        val source = try { fs.resolve(path) } catch (_: IllegalArgumentException) { throw SecurityException() }
        val meetings = File(fs.workspace, "meetings").canonicalFile
        fun checkRetained() {
            if (!SafeFileSystem.contains(meetings, source)) return
            val folder = source.parentFile ?: throw SecurityException()
            if (folder.parentFile != meetings || !source.name.matches(Regex("""audio-[0-9]+-[0-9]+\.wav"""))) {
                throw SecurityException()
            }
            val meta = try { meetingFiles.meta(folder.name) } catch (_: Exception) { throw SecurityException() }
            if (meta["session"] != JsonPrimitive(folder.name) || meta["status"] != JsonPrimitive("stopped") ||
                meta["retain"] != JsonPrimitive(true) || meta["workspaceHidden"] == JsonPrimitive(true)) {
                throw SecurityException()
            }
        }
        checkRetained()
        val maxBytes = 64L * 1024 * 1024
        require(source.isFile && source.canRead() && source.length() in 1..maxBytes)
        val staged = Files.createTempDirectory(context.cacheDir.toPath(), "existing-asr-").toFile()
        try {
            val input = File(staged, "source.${source.extension.take(12)}")
            source.inputStream().use { from -> input.outputStream().use { into ->
                val block = ByteArray(32 * 1024)
                try {
                    var total = 0L
                    while (true) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val read = from.read(block)
                        if (read < 0) break
                        total += read
                        require(total <= maxBytes)
                        into.write(block, 0, read)
                    }
                } finally { block.fill(0) }
            } }
            if (fs.resolve(path) != source) throw SecurityException()
            checkRetained()
            val wav = File(staged, "mono.wav")
            VideoAudio.normalize(input, wav, maxSeconds = 180, sampleRate = ExistingAudioAsr.SAMPLE_RATE)
            val bytes = wav.readBytes()
            try { PcmWav.decode(bytes) } finally { bytes.fill(0) }
        } finally {
            staged.deleteRecursively()
        }
    }
}
