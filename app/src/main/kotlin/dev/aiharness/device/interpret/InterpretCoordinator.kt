package dev.aiharness.device.interpret

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.feature.interpret.CloudProposal
import dev.aiharness.feature.interpret.CloudRoute
import dev.aiharness.ui.interpret.CaptionSpeech
import dev.aiharness.ui.interpret.InterpretHost
import dev.aiharness.ui.interpret.InterpretSessionPort
import dev.aiharness.ui.interpret.PinnedCloudRoutes
import dev.aiharness.ui.interpret.RunChoice
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** One process owner. The Android service promotes a run; the page never opens the microphone. */
@Singleton
internal class InterpretCoordinator @Inject constructor(
    @ApplicationContext context: Context,
    runtime: InterpretRuntime,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val host = InterpretHost(
        scope = scope,
        create = { owner, options ->
            val session = runtime.newSession(owner, options.maxMinutes * 60_000L, options.pair)
            object : InterpretSessionPort {
                override val state = session.state
                override suspend fun propose(route: CloudRoute) = session.proposeCloud(route)
                override suspend fun dismiss(proposal: CloudProposal) = session.dismissCloudProposal(proposal)
                override suspend fun start(choice: RunChoice, translate: Boolean): Boolean = when (choice) {
                    RunChoice.Local -> session.startLocal(translate)
                    is RunChoice.Cloud -> session.startCloud(choice.route, choice.proposal)
                }
                override suspend fun pause() = session.pause()
                override suspend fun edit(sequence: Int, text: String) = session.editOriginal(sequence, text)
                override fun end() = session.end()
            }
        },
        clouds = PinnedCloudRoutes(), // Neither live transport nor a host-pinned alternate is supplied.
        startForeground = { token ->
            ContextCompat.startForegroundService(context, Intent(context, InterpretService::class.java)
                .setAction(InterpretService.ACTION_START).putExtra(InterpretService.EXTRA_TOKEN, token))
        },
        memory = { pair -> InterpretMemoryBudget.measure(context, pair).also { plan ->
            android.util.Log.i("AIH-INTERPRET", "pair=${pair.first.tag}-${pair.second.tag} route=${pair.recognition} " +
                "translate=${plan.translate} available_mb=${plan.availableMb} threshold_mb=${plan.translateNeedMb}")
        } },
        senseVoiceReady = runtime::senseVoiceReady,
        speech = CaptionSpeech(scope, runtime::synthesizeCaption, ::playInterpretCaption),
    )

}
