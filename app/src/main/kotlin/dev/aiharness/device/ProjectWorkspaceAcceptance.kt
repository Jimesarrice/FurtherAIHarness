package dev.aiharness.device

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.EventEntity
import dev.aiharness.core.data.repo.SessionRepository
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import java.io.File
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Explicit scoped diagnostic. Every file/row it removes is a UUID-named fixture it created. */
class ProjectWorkspaceAcceptance @Inject constructor(@ApplicationContext private val context:Context,private val workspace:ApkProjectWorkspace,private val files:MeetingFiles,private val sessions:SessionRepository,private val db:AiHarnessDatabase){
    suspend fun run():String=withContext(Dispatchers.IO){
        val fixture=UUID.randomUUID().toString();val name="accept_${fixture.replace("-","").take(12)}";var project:File?=null;var sessionId:String?=null;var projectToken:String?=null;var meetingToken:String?=null
        val operations=androidFileOperations(SafeFileSystem(File(context.filesDir,"agent-files")))
        try{
            workspace.mutex.withLock{
                project=workspace.project(name);check(!project!!.exists());check(project!!.mkdirs());File(project,".aih-fixture").writeText(fixture);File(project,"project.json").writeText("{\"package\":\"dev.aiharness.fixture\"}");File(project,"source.txt").writeText("project-$fixture")
            }
            check(workspace.entries().any{it.name==name});projectToken=workspace.trash(name);check(workspace.entries().none{it.name==name});workspace.restore(projectToken!!);projectToken=null;check(File(project,"source.txt").readText()=="project-$fixture")
            val session=sessions.create("工程与会议回收验收 $fixture");sessionId=session.id;files.create(session.id);files.append(session.id,"fixture","转写-$fixture",1000,speech=true);files.project(session.id)
            db.eventDao().insert(EventEntity(sessionId=session.id,seq=0,type="user/message",payloadJson=buildJsonObject{put("text","fixture-$fixture")}.toString(),createdAt=System.currentTimeMillis()))
            sessions.setDraft(session.id,"草稿-$fixture");File(files.dir(session.id),"audio-fixture.wav").writeBytes(PcmWav.encode(ShortArray(160)))
            val store=RecordedWorkspaceStore(RoomWorkspaceStore(db),files);val documentId="meeting-${session.id}";check(store.readDoc(documentId)!=null);store.deleteDoc(documentId);files.project(session.id);check(store.readDoc(documentId)==null)
            sessions.delete(session.id);check(db.sessionDao().byId(session.id)==null && !files.exists(session.id));check(db.documentDao().byId(documentId)==null && db.meetingDao().byId(documentId)==null)
            val entry=operations.trashEntries().single{File(it.target).canonicalFile==File(context.filesDir,"agent-files/meetings/${session.id}").canonicalFile};meetingToken=entry.token
            check(!files.restoreFileUndo(operations,entry.token).isError);meetingToken=null
            check(db.sessionDao().byId(session.id)?.draftText=="草稿-$fixture");check(db.eventDao().list(session.id).single().payloadJson.contains(fixture));check(File(files.dir(session.id),"audio-fixture.wav").isFile);check(files.transcript(session.id).contains(fixture));check(db.documentDao().byId(documentId)==null)
            val result=buildJsonObject{put("ok",true);put("host_uid",android.os.Process.myUid());put("path",workspace.configuredPath);put("default_path",workspace.defaultPath);put("project_subdirectory",project!!.path);put("project_trash_restore",true);put("transcript_delete_stays_deleted",true);put("actual_session_repository_used",true);put("meeting_files_enter_existing_trash",true);put("session_events_draft_audio_restored",true);put("deleted_document_stays_hidden_after_session_restore",true);put("fixture",fixture)}.toString()
            val output=File(context.getExternalFilesDir(null),"project-workspace-acceptance").apply{mkdirs()};File(output,"result.json").writeText(result);result
        }finally{
            projectToken?.let{runCatching{workspace.restore(it)}}
            project?.let{created->workspace.mutex.withLock{if(created.isDirectory && File(created,".aih-fixture").readText()==fixture && created.name==name && created.canonicalFile.parentFile==File(workspace.configuredPath).canonicalFile)check(created.deleteRecursively())}}
            sessionId?.let{id->
                if(files.exists(id)){
                    check(files.transcript(id).contains(fixture));if(db.sessionDao().byId(id)!=null)sessions.delete(id) else files.trashSession(id)
                }
                operations.trashEntries().filter{File(it.target).canonicalFile==File(context.filesDir,"agent-files/meetings/$id").canonicalFile}.forEach{operations.purgeTrash(it.token,true)}
            }
        }
    }
}
