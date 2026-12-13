package dev.aiharness.device.speech

import android.content.Context
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.AppLocalChatModelSource
import dev.aiharness.device.CloudDictationOwner
import dev.aiharness.device.CloudDictationRequestHandoff.Result
import dev.aiharness.device.CloudDictationRequestResolver
import dev.aiharness.device.CloudDictationTransportAdapter
import dev.aiharness.device.CloudDictationUploadGate.RouteKind
import dev.aiharness.device.MeetingRecorder
import dev.aiharness.device.SpeechAssets
import dev.aiharness.feature.chat.ChatCloudDictationSource
import dev.aiharness.feature.chat.ChatCloudDictationSource.Attempt
import dev.aiharness.feature.chat.ChatCloudDictationSource.Proposal
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

internal fun interface RunCloudPcm {
    suspend fun run(
        isCurrent: () -> Boolean,
        authorizeMic: suspend () -> Boolean,
        admission: CloudMicStartAdmission,
        offer: (ByteArray) -> Boolean,
    )
}

/** Owner-thread entry for production and offline fakes. Only the PCM producer runs on a worker. */
internal class ForegroundCloudDictation(
    private val owner: CloudDictationOwner,
    private val hasPermission: () -> Boolean,
    private val mutableEnabled: MutableStateFlow<Boolean> = MutableStateFlow(false),
    private val capture: RunCloudPcm,
) : ChatCloudDictationSource {
    override val enabled: StateFlow<Boolean> = mutableEnabled
    private var activeAttempt: Attempt? = null

    fun updateEnabled(enabled: Boolean) {
        // Close the worker's admission before publishing off, not via a later UI observer.
        if (!enabled) activeAttempt?.revoke()
        mutableEnabled.value = enabled
    }

    override fun begin(chatId: String, isCurrent: () -> Boolean): Attempt? {
        fun allowed() = enabled.value && isCurrent()
        if (!allowed()) return null
        activeAttempt?.revoke()
        val activation = owner.activate(chatId)
        val attempt = checkNotNull(owner.begin(activation))
        val admission = CloudMicStartAdmission()
        return object : Attempt {
            private var presented: Proposal? = null
            private var exact: dev.aiharness.device.CloudDictationUploadGate.Proposal? = null
            private var revoked = false
            private var collected = false
            private var captureJob: Job? = null
            private fun isLive() = !revoked && allowed()
            private fun mayUpload() = isLive() && hasPermission()

            override suspend fun propose(): Proposal? {
                if (!isLive()) return null
                val proposal = owner.resolveProposal(attempt) ?: return null
                if (!isLive()) return null
                val target = proposal.display
                if (!target.origin.startsWith("https://")) return null
                exact = proposal
                return Proposal(target.provider, target.modelOrOperation, target.routeKind == RouteKind.FIXED_OPERATION,
                    target.origin).also { presented = it }
            }

            override fun confirm(proposal: Proposal): Flow<SpeechInputEvent>? {
                if (!isLive() || presented !== proposal) return null
                val recipient = exact ?: return null
                if (!owner.confirm(attempt, recipient, recipient.display)) return null
                presented = null
                exact = null
                // Local variables below are the *originating* activation and real capture token.
                val actualCapture = recipient.capture
                return flow {
                    check(!collected)
                    collected = true
                    try {
                        var unexpectedEnd = false
                        coroutineScope {
                            if (!isLive()) return@coroutineScope
                            if (!hasPermission()) throw CloudCaptureFailure("record_audio_permission_missing")
                            // A single outstanding PCM including transfer AND request. No queued next utterance.
                            val occupied = AtomicBoolean(false)
                            val pcm = Channel<ByteArray>(1, onUndeliveredElement = { it.fill(0) })
                            val recorder = launch(start = CoroutineStart.LAZY) {
                                capture.run(::isLive, { owner.revalidate(attempt, recipient, ::mayUpload) }, admission) { bytes ->
                                    occupied.compareAndSet(false, true) && pcm.trySend(bytes).isSuccess
                                }
                            }
                            // Close on completion even if revocation cancels the producer before its body runs.
                            recorder.invokeOnCompletion { pcm.close() }
                            captureJob = recorder
                            recorder.start()
                            var ordinal = 0
                            var textLength = 0
                            try {
                                for (bytes in pcm) {
                                    val result = try {
                                        if (!isLive()) break
                                        if (!hasPermission()) throw CloudCaptureFailure("record_audio_permission_missing")
                                        owner.handoff(activation, actualCapture, ordinal.toLong(), bytes, ::mayUpload)
                                    } finally {
                                        bytes.fill(0)
                                    }
                                    currentCoroutineContext().ensureActive()
                                    if (!isLive()) break
                                    if (!hasPermission()) throw CloudCaptureFailure("record_audio_permission_missing")
                                    when (result) {
                                        Result.Rejected -> throw CloudCaptureFailure("cloud_recipient_changed")
                                        Result.Failed -> throw CloudCaptureFailure("cloud_request_failed")
                                        is Result.Delivered -> {
                                            if (result.text.length > MAX_TEXT - textLength) throw CloudCaptureFailure("cloud_session_limit")
                                            textLength += result.text.length
                                            emit(SpeechInputEvent.Final(ordinal++, result.text, SpeechInputRoute.CLOUD))
                                            if (ordinal == MAX_UTTERANCES) throw CloudCaptureFailure("cloud_session_limit")
                                            occupied.set(false)
                                        }
                                    }
                                }
                                unexpectedEnd = isLive()
                            } finally {
                                // Cancellation is never a flush. Revoke before joining capture cleanup.
                                revoke()
                                pcm.cancel()
                            }
                        }
                        // An unexpectedly exhausted producer is not successful completion.
                        if (unexpectedEnd && allowed()) emit(SpeechInputEvent.Failed("cloud_capture_failed"))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: CloudCaptureFailure) {
                        if (allowed()) emit(SpeechInputEvent.Failed(e.code))
                    } catch (_: SecurityException) {
                        if (allowed()) emit(SpeechInputEvent.Failed("record_audio_permission_denied"))
                    } catch (_: Exception) {
                        if (allowed()) emit(SpeechInputEvent.Failed("cloud_capture_failed"))
                    } catch (_: LinkageError) {
                        if (allowed()) emit(SpeechInputEvent.Failed("cloud_capture_failed"))
                    } finally {
                        revoke()
                    }
                }
            }

            override fun revoke() {
                admission.revoke()
                if (revoked) return
                revoked = true
                if (activeAttempt === this) activeAttempt = null
                presented = null
                exact = null
                owner.leave(activation)
                val recorder = captureJob
                captureJob = null
                recorder?.cancel()
            }
        }.also { activeAttempt = it }
    }

    private companion object {
        const val MAX_UTTERANCES = 12
        const val MAX_TEXT = 16_384
    }
}

/** One process owner, including any handoff still unwinding after Activity/page replacement. */
@Singleton
internal class CloudDictationRuntime @Inject constructor(
    @ApplicationContext context: Context,
    settings: SettingsStore,
    providers: ProviderRepository,
    assets: SpeechAssets,
    recorder: MeetingRecorder,
    localModels: AppLocalChatModelSource,
) {
    private val meter = DictationLevelMeter()
    val level = meter.level
    val source: ChatCloudDictationSource by lazy {
        val transport by lazy { CloudDictationTransportAdapter.create() }
        val enabled = MutableStateFlow(false)
        val owner = CloudDictationOwner {
            CloudDictationRequestResolver.fromRepositories(settings, providers, transport) { enabled.value }
        }
        val platform = AndroidQwen3AsrPcmPlatform(context, minBufferSamples = SileroVadSegmenter.MAX_CHUNK_SAMPLES, meter = meter)
        val capture = CloudDictationPcmCapture(platform, assets::withVerifiedCloudVad, recorder::withIdleMicrophone,
            { model -> SileroVadSegmenter(model, localModels) })
        ForegroundCloudDictation(owner, platform::hasRecordAudioPermission, enabled, RunCloudPcm(capture::run)).also { route ->
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                settings.cloudDictationEnabled.collect(route::updateEnabled)
            }
        }
    }
}

@HiltViewModel
internal class CloudDictationDependencies @Inject constructor(runtime: CloudDictationRuntime) : ViewModel() {
    val source = runtime.source
    val level = runtime.level
}
