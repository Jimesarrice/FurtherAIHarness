package dev.aiharness.device

import dev.aiharness.core.workspace.*

/** File-backed recordings and manually imported meetings share one workspace contract. */
class RecordedWorkspaceStore(private val delegate:WorkspaceStore,private val files:MeetingFiles):WorkspaceStore by delegate {
    override suspend fun deleteDoc(id:String){
        val sessionId=id.removePrefix("meeting-")
        if(id.startsWith("meeting-") && Regex("[A-Za-z0-9_-]{1,100}").matches(sessionId) && files.canUseActiveMeeting(sessionId))files.hideWorkspaceDocument(sessionId)
        else delegate.deleteDoc(id)
    }
    override suspend fun listMeetings():List<MeetingView>{files.reconcileWorkspace();return delegate.listMeetings()}
    override suspend fun readMeeting(idOrTitle:String?):MeetingView? {
        files.reconcileWorkspace()
        val key=idOrTitle?.trim()
        val direct=delegate.readMeeting(key)
        if(direct!=null || key.isNullOrBlank())return direct
        // Accept the session id and transcript document id emitted by meeting references.
        return if(Regex("[A-Za-z0-9_-]{1,100}").matches(key) && files.exists(key))delegate.readMeeting("meeting-$key") else null
    }
    override suspend fun updateMeetingSummary(id:String,summary:String):MeetingView? {
        files.reconcileWorkspace();return delegate.updateMeetingSummary(id,summary)
    }
    override suspend fun deleteMeeting(id:String) {
        val sessionId=id.removePrefix("meeting-")
        if(id.startsWith("meeting-") && Regex("[A-Za-z0-9_-]{1,100}").matches(sessionId) && files.canUseActiveMeeting(sessionId)){
            // Removing a workspace entry preserves the recording in its chat session.
            files.hideWorkspaceMeeting(sessionId)
        }else delegate.deleteMeeting(id)
    }
}
