package dev.aiharness.device

import android.app.Application
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.BuildConfig
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],shadows=[ProjectStorageEnvironment::class])
class ApkProjectWorkspaceTest{
    private fun setup():ApkProjectWorkspace{val app=ApplicationProvider.getApplicationContext<Application>();app.getSharedPreferences("apk-project-workspace",0).edit().clear().commit();ProjectStorageEnvironment.permitted=true;return ApkProjectWorkspace(app,CapabilityBroker(app))}
    private fun sample(workspace:ApkProjectWorkspace,name:String="demo"):File{val project=workspace.project(name);project.mkdirs();File(project,"project.json").writeText("{\"package\":\"dev.example.demo\"}");File(project,"src").mkdirs();File(project,"src/Main.java").writeText("class Main{}");return project}
    @Test fun defaultDirectoryIsSharedProjectAndDeniedAccessNeverCreatesPrivateFallback()=runBlocking{
        val workspace=setup();assertEquals(File(Environment.getExternalStorageDirectory(),"Project").path,workspace.configuredPath)
        ProjectStorageEnvironment.permitted=false;assertFailsWith<IllegalStateException>{workspace.entries()};assertTrue(workspace.status().contains("\"storage_access\":false"));Unit
    }
    @Test fun legacyProjectsAreCopiedVerifiedAndNeverResurrectedFromLegacyAfterTrash()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val workspace=setup();val old=File(workspace.legacyRoot,"legacy");old.mkdirs();File(old,"project.json").writeText("{}");File(old,"source.java").writeText("original")
        assertTrue(workspace.entries().any{it.name=="legacy"});assertEquals("original",File(workspace.project("legacy"),"source.java").readText());assertTrue(old.isDirectory)
        val token=workspace.trash("legacy");assertTrue(workspace.entries().none{it.name=="legacy"});assertTrue(workspace.trashed().contains(token));workspace.changeRoot(File(Environment.getExternalStorageDirectory(),"OtherProjectRoot").path);assertTrue(workspace.trashed().contains(token));workspace.restore(token);assertTrue(workspace.entries().any{it.name=="legacy"});Unit
    }
    @Test fun changingRootCopiesContentPreservesOldAndRejectsConflictsAndOverlap()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val workspace=setup();val original=sample(workspace);val target=File(Environment.getExternalStorageDirectory(),"CustomProjects")
        workspace.changeRoot(target.path);assertEquals(target.canonicalPath,workspace.configuredPath);assertTrue(original.isDirectory);assertEquals("class Main{}",File(workspace.project("demo"),"src/Main.java").readText())
        val conflict=File(Environment.getExternalStorageDirectory(),"ConflictProjects");File(conflict,"demo").mkdirs();File(conflict,"demo/project.json").writeText("different")
        assertFailsWith<IllegalArgumentException>{workspace.changeRoot(conflict.path)};assertEquals(target.canonicalPath,workspace.configuredPath);assertEquals("different",File(conflict,"demo/project.json").readText())
        assertFailsWith<IllegalArgumentException>{workspace.changeRoot(File(target,"Nested").path)};assertFailsWith<IllegalArgumentException>{workspace.changeRoot(Environment.getExternalStorageDirectory().path)};assertFailsWith<IllegalArgumentException>{workspace.changeRoot(File(Environment.getExternalStorageDirectory(),"Android/private").path)};assertFailsWith<IllegalArgumentException>{workspace.project("../escape")};Unit
    }
    @Test fun reviewedProjectTrashRejectsEditsNewRowsRevokedAccessAndOldRoot()=runBlocking {
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val workspace=setup();val kind=ProjectTrash.Kind.APK
        sample(workspace);val token=workspace.trash("demo")
        val source=workspace.trashRows(kind).single()
        val backup=File(source.location.directory, "$token/src/Main.java")
        val initial=workspace.previewTrash(kind,source)
        val date=backup.lastModified()
        backup.writeText("class Fork{}");backup.setLastModified(date)
        assertFailsWith<IllegalStateException>{workspace.purgeTrash(kind,initial)}
        assertEquals("class Fork{}",backup.readText())
        val partition=workspace.previewTrash(kind,null)
        sample(workspace,"next");workspace.trash("next")
        assertFailsWith<IllegalStateException>{workspace.purgeTrash(kind,partition)}
        val old=workspace.previewTrash(kind,null)
        ProjectStorageEnvironment.permitted=false
        try {
            assertFailsWith<IllegalStateException>{workspace.trashRows(kind)}
            assertFailsWith<IllegalStateException>{workspace.purgeTrash(kind,old)}
        } finally { ProjectStorageEnvironment.permitted=true }
        workspace.changeRoot(File(Environment.getExternalStorageDirectory(),"EFixtureProjects").path)
        assertFailsWith<IllegalStateException>{workspace.purgeTrash(kind,old)}
        assertTrue(backup.isFile)
        assertEquals(2,workspace.trashRows(kind).size)
    }

    @Test fun restoreNeverOverwritesCurrentProject()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val workspace=setup();sample(workspace);val token=workspace.trash("demo");val current=sample(workspace);File(current,"src/Main.java").writeText("new version")
        val row=workspace.trashRows(ProjectTrash.Kind.APK).single { it.token==token }
        assertFailsWith<IllegalArgumentException>{workspace.restoreTrash(ProjectTrash.Kind.APK,row)};assertEquals("new version",File(current,"src/Main.java").readText());assertTrue(workspace.trashed().contains(token));Unit
    }
    @Test fun cleanupRemainderIsNotRestorableByEitherProjectEntryPoint() = runBlocking {
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val workspace = setup()
        sample(workspace, "remainder")
        val kind = ProjectTrash.Kind.APK
        val token = workspace.trash("remainder")
        val entry = workspace.trashRows(kind).single { it.token == token }
        val backup = File(entry.location.directory, token)
        // Fixture for a partial delete after project.json was removed.
        assertTrue(File(backup, kind.purgeMarker).createNewFile())
        assertTrue(File(backup, kind.marker).delete())
        val remainder = workspace.trashRows(kind).single { it.token == token }
        assertFailsWith<IllegalArgumentException> { workspace.restore(token) }
        assertFailsWith<IllegalArgumentException> { workspace.restoreTrash(kind, remainder) }
        assertEquals(1, workspace.purgeTrash(kind, workspace.previewTrash(kind, remainder)).deleted)
        assertFalse(backup.exists())
    }
}
