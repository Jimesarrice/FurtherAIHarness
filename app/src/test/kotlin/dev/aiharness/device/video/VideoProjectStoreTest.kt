package dev.aiharness.device.video

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.BuildConfig
import dev.aiharness.core.engine.SpeechSynthesisService
import dev.aiharness.device.ApkProjectWorkspace
import dev.aiharness.device.CapabilityBroker
import dev.aiharness.device.ProjectStorageEnvironment
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],shadows=[ProjectStorageEnvironment::class])
class VideoProjectStoreTest{
    private fun setup():Pair<VideoProjectStore,ApkProjectWorkspace>{
        val app=ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("apk-project-workspace",0).edit().clear().commit()
        app.getSharedPreferences("video-studio-confirmations",0).edit().clear().commit()
        ProjectStorageEnvironment.permitted=true
        val workspace=ApkProjectWorkspace(app,CapabilityBroker(app))
        return VideoProjectStore(app,workspace) to workspace
    }
    @Test fun confirmationIsPrivateAndBoundToExactlyWhatTheUserRead()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val(store,_)=setup();val created=store.create("确认验收","两句视频")
        val draft=store.script(created.id,listOf("第一句","第二句"));assertFalse(draft.confirmed)
        store.use(draft.id){patch("confirmed" to JsonPrimitive(true),"scriptConfirmed" to JsonPrimitive(true))}
        assertFalse(store.get(draft.id).confirmed)
        assertFailsWith<IllegalStateException>{store.confirmFromUi(draft.id,draft.revision,"wrong")}
        val confirmed=store.confirmFromUi(draft.id,draft.revision,draft.scriptDigest);assertTrue(confirmed.confirmed)
        store.use(draft.id){patch("revision" to JsonPrimitive(draft.revision+1))}
        assertFalse(store.get(draft.id).confirmed)
        store.use(draft.id){patch("revision" to JsonPrimitive(draft.revision))}
        store.use(draft.id){val rows=load().getValue("sentences").jsonArray.toMutableList();rows[0]=VideoSentence("s1","未经确认的新文案").json();patch("sentences" to JsonArray(rows))}
        assertFalse(store.get(draft.id).confirmed)
        assertFailsWith<IllegalStateException>{store.confirmFromUi(draft.id,draft.revision,draft.scriptDigest)}
        val next=store.script(draft.id,listOf("用户下一版"));assertFalse(next.confirmed)
        assertFailsWith<IllegalStateException>{store.confirmFromUi(next.id,draft.revision,next.scriptDigest)}
        Unit
    }
    @Test fun cleanupRequiresACompletedMovieAndNeverDeletesSourcesOrFullTracks()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val(store,_)=setup();val p=store.create("清理验收","cleanup")
        assertFailsWith<IllegalStateException>{store.cleanupFromUi(p.id,true)}
        val dry="audio/segments/dry.wav";val mix="audio/segments/mix.wav"
        val keep=listOf("code/scene.js","script/script.md","audio/takes/original.m4a","audio/narration.wav",VideoSfx.PATH,dry,mix,"exports/final.mp4")
        val generated=listOf("audio/segments/s1.wav","audio/encoded/a.m4a","frames/key.png","exports/failed.mp4.part")
        store.use(p.id){(keep+generated).forEach{write(it,it.toByteArray())};patch("output" to JsonPrimitive("exports/final.mp4"),"narrationTrack" to JsonPrimitive(dry),"audioTrack" to JsonPrimitive(mix),"cleanupPending" to JsonPrimitive(true),"intermediates" to JsonArray((keep+generated).map(::JsonPrimitive)))}
        store.cleanupFromUi(p.id,false)
        store.use(p.id){(keep+generated).forEach{assertTrue(file(it).isFile)};patch("cleanupPending" to JsonPrimitive(true))}
        store.cleanupFromUi(p.id,true)
        store.use(p.id){keep.forEach{assertEquals(it,file(it).readText())};generated.forEach{assertFalse(file(it).exists())}}
        Unit
    }
    @Test fun exportRejectsChangedOrRemovedSfxRecipeBeforeEncodingOrRendering()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val(store,_)=setup()
        val app=ApplicationProvider.getApplicationContext<Application>()
        val draft=store.script(store.create("混音验收","stale mix").id,listOf("配音"))
        store.confirmFromUi(draft.id,draft.revision,draft.scriptDigest)
        val recipe=Json.parseToJsonElement("""{"sounds":[],"triggers":[]}""").jsonObject
        val written=store.saveSfx(draft.id,recipe)
        assertEquals(VideoSfx.PATH,written.text("path"))
        val dry="audio/dry.wav";val mix="audio/mix.wav"
        store.use(draft.id){
            write(dry,byteArrayOf(1));write(mix,byteArrayOf(2))
            patch("durationUs" to JsonPrimitive(100_000),"narrationTrack" to JsonPrimitive(dry),
                "audioTrack" to JsonPrimitive(mix),"audioMixSfxDigest" to JsonPrimitive(written.text("digest")))
            requireFreshMix()
        }
        val voice=object:SpeechSynthesisService{
            override suspend fun isAvailable()=false
            override suspend fun synthesize(text:String,voice:String?):ByteArray=error("Unexpected synthesis")
        }
        val studio=VideoStudio(app,store,voice,VideoWebRenderer(app))
        suspend fun assertStale(){
            val job=studio.export(draft.id)
            val result=withTimeout(15000){
                while(studio.status(job.id)?.status=="RUNNING")delay(10)
                checkNotNull(studio.status(job.id))
            }
            assertEquals("FAILED",result.status)
            assertTrue(result.message.contains("video_audio_merge"),result.message)
            assertTrue(result.files.isEmpty())
            store.use(draft.id){assertContentEquals(byteArrayOf(1),file(dry).readBytes());assertContentEquals(byteArrayOf(2),file(mix).readBytes())}
        }
        // External edit changes even a semantically equivalent recipe's bytes.
        store.use(draft.id){write(VideoSfx.PATH,(recipe.toString()+"\n").toByteArray())}
        assertStale()
        store.use(draft.id){assertTrue(file(VideoSfx.PATH).delete())}
        assertStale()
        // Explicit re-saving also invalidates the previous mix, even if the bytes match it.
        store.saveSfx(draft.id,recipe)
        assertStale()
    }

    @Test fun videoProjectsMigrateWithProjectRootButDoNotBecomeApkBuildProjects()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val(store,workspace)=setup();val p=store.create("迁移验收","migrate");val old=File(p.path)
        store.script(p.id,listOf("保留文案"));assertTrue(workspace.entries().none{it.name==p.id})
        val root=File(Environment.getExternalStorageDirectory(),"VideoNewProjects")
        workspace.changeRoot(root.path)
        assertTrue(old.isDirectory);val moved=store.get(p.id);assertEquals(File(root,p.id).canonicalPath,File(moved.path).canonicalPath);assertEquals("保留文案",moved.script)
        Unit
    }
    @Test fun deniedAccessAndPathEscapesCannotWriteOutsideProject()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val(store,_)=setup();val p=store.create("路径验收","boundaries")
        store.use(p.id){assertFailsWith<IllegalArgumentException>{file("../outside")};assertFailsWith<IllegalArgumentException>{file("/storage/emulated/0/outside")}}
        store.use(p.id){patch("output" to JsonPrimitive("../../outside.mp4"))}
        assertFailsWith<IllegalArgumentException>{store.get(p.id)}
        ProjectStorageEnvironment.permitted=false
        assertFailsWith<IllegalStateException>{store.create("拒绝","no hidden fallback")}
        Unit
    }
    @Test fun namesFromContextAndRecoversTheSameProjectWithoutOverwriting()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val (store,workspace)=setup()
        val project=store.create("视频工程","制作关于《城市雨夜》的短片")
        assertEquals("城市雨夜",project.title)
        val draft=store.script(project.id,listOf("保留内容"))
        store.confirmFromUi(draft.id,draft.revision,draft.scriptDigest)
        val token=store.trash(project.id)
        assertTrue(store.list().none{it.id==project.id})
        assertEquals("城市雨夜",store.trashed().single{it.token==token}.title)
        assertFalse(token in workspace.trashed())
        val directory=File(project.path)
        assertTrue(directory.mkdir())
        assertFailsWith<IllegalArgumentException>{store.restore(token)}
        assertTrue(directory.delete())
        assertEquals(project.id,store.restore(token))
        assertTrue(store.get(project.id).confirmed)
        assertEquals("保留内容",store.get(project.id).script)
        assertTrue(store.trashed().none{it.token==token})
        val fallback=store.create("","请新建视频工程")
        assertEquals(fallback.id,fallback.title)
    }

    @Test fun reviewedVideoPartitionIsTypeIsolatedAndBusyGateDoesNotMutate()=runBlocking {
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val(store,workspace)=setup();val app=ApplicationProvider.getApplicationContext<Application>()
        val voice=object:SpeechSynthesisService {
            override suspend fun isAvailable()=false
            override suspend fun synthesize(text:String,voice:String?):ByteArray=error("Unexpected synthesis")
        }
        val studio=VideoStudio(app,store,voice,VideoWebRenderer(app))
        val p=store.create("待清理视频","synthetic fixture")
        val active=store.create("活跃视频","synthetic fixture")
        val token=store.trash(p.id)
        val apk=workspace.project("fixtureapk").apply { mkdirs() }
        File(apk,"project.json").writeText("{}")
        val apkToken=workspace.trash("fixtureapk")
        val preview=studio.whileIdle { store.previewTrash(null) }
        assertEquals(listOf(token),preview.entries.map { it.token })
        assertFailsWith<IllegalStateException>{workspace.purgeTrash(dev.aiharness.device.ProjectTrash.Kind.APK,preview)}
        studio.whileIdle {
            assertFailsWith<IllegalStateException>{studio.whileIdle { store.purgeTrash(preview) }}
            assertEquals(token,store.trashRows().single().token)
        }
        val restoredTarget=File(p.path).apply { assertTrue(mkdir()) }
        assertFailsWith<IllegalArgumentException>{studio.whileIdle { store.restoreTrash(preview.entries.single()) }}
        assertTrue(restoredTarget.delete())
        val result=studio.whileIdle { store.purgeTrash(preview) }
        assertEquals(1,result.deleted);assertTrue(result.failures.isEmpty())
        assertEquals(listOf(apkToken),workspace.trashed())
        assertEquals(active.id,store.get(active.id).id)
    }

    @Test fun partialVideoPurgeCannotRestoreEvenWithOriginalTypeMarker() = runBlocking {
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val (store, _) = setup()
        val video = store.create("清理残件", "synthetic fixture")
        val token = store.trash(video.id)
        val before = store.trashRows().single { it.token == token }
        val backup = File(before.location.directory, token)
        assertTrue(File(backup, before.kind.purgeMarker).createNewFile())
        val remainder = store.trashRows().single { it.token == token }
        assertFailsWith<IllegalArgumentException> { store.restore(token) }
        assertFailsWith<IllegalArgumentException> { store.restoreTrash(remainder) }
        assertEquals(1, store.purgeTrash(store.previewTrash(remainder)).deleted)
        assertFalse(backup.exists())
    }

    @Test fun defaultFrameClockIs1080p60AndRoundsUpTheLastPartialFrame(){
        val f=VideoFormat();assertEquals(1920,f.width);assertEquals(1080,f.height);assertEquals(60,f.fps)
        assertEquals(126L,f.frames(2100000));assertEquals(127L,f.frames(2100001))
        assertFailsWith<IllegalArgumentException>{VideoFormat(1919,1080,60)}
    }
}
