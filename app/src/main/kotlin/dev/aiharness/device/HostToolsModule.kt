package dev.aiharness.device

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.aiharness.agent.HostTools
import javax.inject.Singleton

@Module @InstallIn(SingletonComponent::class)
object HostToolsModule {
    @Provides @Singleton fun localContentAudit(store: ToolAuditStore): dev.aiharness.feature.chat.LocalContentAudit =
        dev.aiharness.feature.chat.LocalContentAudit { sessionId, destination, sources, decision ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                store.recordLocalContentDecision(sessionId, destination, sources, decision)
            }
        }
    @Provides @Singleton fun sessionDeletion(files:MeetingFiles,recorder:MeetingRecorder):dev.aiharness.core.data.repo.SessionDeletionHandler =
        object:dev.aiharness.core.data.repo.SessionDeletionHandler {
            override suspend fun preview(id:String)=recorder.withIdleSession(id){files.previewDeletion(id)}
            override suspend fun delete(id:String)=recorder.withIdleSession(id){files.trashSession(id,requireMediaConsent=true)}
            override suspend fun deleteConfirmed(id:String,fingerprint:String)=recorder.withIdleSession(id){files.trashSession(id,fingerprint,requireMediaConsent=true)}
        }
    @Provides @Singleton fun workspaceStore(room:dev.aiharness.core.data.workspace.RoomWorkspaceStore,files:MeetingFiles):dev.aiharness.core.workspace.WorkspaceStore = RecordedWorkspaceStore(room,files)
    @Provides @Singleton fun hostTools(impl:AndroidHostTools):HostTools=impl
}
