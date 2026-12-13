package dev.aiharness.ui.interpret

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.data.settings.InterpretPair
import dev.aiharness.core.data.settings.InterpretRoutePreference
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import dev.aiharness.device.interpret.InterpretCoordinator
import dev.aiharness.feature.interpret.CloudProposal
import dev.aiharness.feature.interpret.InterpretationPair
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@HiltViewModel
internal class InterpretViewModel @Inject constructor(
    coordinator: InterpretCoordinator,
    private val settings: SettingsStore,
    private val workspace: RoomWorkspaceStore,
) : ViewModel() {
    private val host = coordinator.host
    private val page = Any()
    private var attached = false
    private var defaultsJob: kotlinx.coroutines.Job? = null
    val state = host.state

    fun enter() {
        if (attached || !host.attach(page)) return
        attached = true
        val options = state.value.options
        defaultsJob = viewModelScope.launch {
            val defaults = settings.interpretSettings.first()
            val requestedRoute = defaults.route.asChoice()
            if (state.value.options == options) {
                val selected = SessionOptions(InterpretationPair.valueOf(defaults.pair.name), requestedRoute, maxMinutes = defaults.maxMinutes)
                host.configure(page, selected, useAvailableDefault = true)
            }
        }
    }

    fun leave() { attached = false; defaultsJob?.cancel(); host.leave(page) }
    fun configure(options: SessionOptions) = host.configure(page, options)
    fun speak(sequence: Int) = host.speak(page, sequence)
    fun edit(sequence: Int, text: String) = host.edit(page, sequence, text)
    val captionSpeech = host.captionSpeech
    fun start(localFallback: Boolean) = host.start(page, localFallback)
    fun pause() = host.pause(page)
    fun stop() = host.stop(page)
    fun reset() = host.reset(page)
    fun confirmCloud(proposal: CloudProposal) = host.confirmCloud(page, proposal)
    fun cancelCloud() = host.cancelCloud(page)

    /** Deliver only an exact saved recording, not a title lookup or a reconstructed loose string. */
    fun summary(recordId: String, request: String, onDraft: (String?) -> Unit) {
        if (state.value.session.recordId != recordId) return
        viewModelScope.launch {
            val content = try {
                workspace.readDoc(recordId)?.takeIf { isInterpretRecording(it, recordId) }?.content
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (attached && state.value.session.recordId == recordId) onDraft(content?.let { "$request\n\n$it" })
        }
    }

    override fun onCleared() = leave()
}

@HiltViewModel
internal class InterpretSettingsViewModel @Inject constructor(private val store: SettingsStore) : ViewModel() {
    val defaults = store.interpretSettings
    fun pair(pair: InterpretationPair) = viewModelScope.launch { store.setInterpretPair(InterpretPair.valueOf(pair.name)) }
    fun route(route: RouteChoice) = viewModelScope.launch { store.setInterpretRoute(InterpretRoutePreference.valueOf(route.name)) }
    fun duration(minutes: Int) = viewModelScope.launch { store.setInterpretMaxMinutes(minutes) }
}

internal fun InterpretRoutePreference.asChoice(): RouteChoice = RouteChoice.valueOf(name)
