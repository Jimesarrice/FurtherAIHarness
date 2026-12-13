package dev.aiharness.device.video

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.aiharness.core.data.settings.SettingsStore

/** Access the same application-scoped coordinator from platform callbacks and acceptance tools. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface VideoStudioEntryPoint{
    fun studio():VideoStudio
    fun tools():VideoTools
    fun settings():SettingsStore
    fun hostTools():dev.aiharness.device.AndroidHostTools
    fun chatInteraction():VideoChatInteraction
}
