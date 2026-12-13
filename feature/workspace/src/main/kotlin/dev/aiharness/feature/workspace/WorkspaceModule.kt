package dev.aiharness.feature.workspace

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object WorkspaceModule {

    @Provides
    @Singleton
    fun documentAiRunner(impl: CloudDocumentAiRunner): DocumentAiRunner = impl

    @Provides
    fun meetingActionExtractor(impl: StreamingMeetingActionExtractor): MeetingActionExtractor = impl

    @Provides
    fun meetingActionConfigurations(impl: StoredMeetingActionConfigurationSource): MeetingActionConfigurationSource = impl

    @Provides
    fun meetingActionEngines(impl: AdapterMeetingActionEngineFactory): MeetingActionEngineFactory = impl
}
