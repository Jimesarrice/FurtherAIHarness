package dev.aiharness.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import dev.aiharness.feature.workspace.MeetingTranscriptSource
import dev.aiharness.feature.workspace.MeetingPlaybackPage
import dev.aiharness.feature.workspace.MeetingPlaybackSource
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/** Main-thread binding for one exact navigation entry, including when the NavHost keeps it composed. */
internal class MeetingTranscriptPage(
    private val navController: NavController,
    private val entry: NavBackStackEntry,
    private val hostLifecycle: Lifecycle,
    private val reader: MeetingTranscriptSource,
) {
    private val meetingId = entry.arguments?.getString("meetingId").orEmpty()
    private var attached = false
    var source: MeetingTranscriptSource? by mutableStateOf(null)
        private set

    fun attach(): () -> Unit {
        check(!attached)
        attached = true
        val observer = LifecycleEventObserver { _, _ -> updateActivation() }
        val destinationListener = NavController.OnDestinationChangedListener { _, _, _ -> updateActivation() }
        hostLifecycle.addObserver(observer)
        entry.lifecycle.addObserver(observer)
        navController.addOnDestinationChangedListener(destinationListener)
        updateActivation()
        return {
            attached = false
            deactivate()
            navController.removeOnDestinationChangedListener(destinationListener)
            entry.lifecycle.removeObserver(observer)
            hostLifecycle.removeObserver(observer)
        }
    }

    private fun isActive() = attached && meetingId.isNotBlank() && navController.currentBackStackEntry === entry &&
        entry.lifecycle.currentState == Lifecycle.State.RESUMED && hostLifecycle.currentState == Lifecycle.State.RESUMED

    private fun deactivate() {
        val old = source as? Activation
        source = null
        old?.closePlayback()
    }

    private fun updateActivation() {
        if (!isActive()) deactivate()
        else if (source == null) source = Activation()
    }

    // New identity on every resume/re-entry, even if the destination and transcript are unchanged.
    private inner class Activation : MeetingTranscriptSource, MeetingPlaybackSource {
        private var playback: MeetingPlaybackPage? = null
        private var opening: Any? = null

        fun closePlayback() {
            opening = null
            playback?.close()
            playback = null
        }

        override suspend fun openPlayback(meetingId: String, transcript: String): MeetingPlaybackPage? {
            val provider = reader as? MeetingPlaybackSource ?: return null
            if (meetingId != this@MeetingTranscriptPage.meetingId || !isCurrent()) return null
            closePlayback()
            val token = Any().also { opening = it }
            val page = provider.openPlayback(meetingId, transcript) ?: return null
            try {
                coroutineContext.ensureActive()
                if (opening !== token || !isCurrent()) return null
                playback = page
                return page
            } finally {
                if (playback !== page) page.close()
            }
        }
        override suspend fun read(meetingId: String, expectedTranscript: String): List<String>? {
            if (meetingId != this@MeetingTranscriptPage.meetingId || !isCurrent()) return null
            val blocks = reader.read(meetingId, expectedTranscript)
            return blocks.takeIf { isCurrent() }
        }

        private fun isCurrent() = source === this && isActive()
    }
}
