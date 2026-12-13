package dev.aiharness.device.video

import android.os.Environment
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoWorkflowDeviceTest{
    @Test fun confirmedProjectUsesRealLocalTtsImportedRecordingAndReexportsAfterCleanup()=runBlocking{
        val instrument=InstrumentationRegistry.getInstrumentation();val context=instrument.targetContext
        assumeTrue("用户需在系统页授予测试版 Project 文件访问",Environment.isExternalStorageManager())
        assumeTrue("请在语音设置准备音色模型",File(context.filesDir,"speech-models/qwen3-tts-customvoice-0.6b/qwen3-tts-0.6b-q8_0.gguf.verified").isFile)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrument.uiAutomation.executeShellCommand("am start -W -n ${context.packageName}/dev.aiharness.MainActivity")).use{it.readBytes()}
        instrument.waitForIdleSync()
        val entry=EntryPointAccessors.fromApplication(context,VideoStudioEntryPoint::class.java)
        val studio=entry.studio();val tools=entry.tools();val settings=entry.settings();val before=settings.settings.first()
        val acceptance=File(context.getExternalFilesDir(null),"v190-acceptance").apply{mkdirs()}
        suspend fun tool(name:String,args:JsonObject):JsonObject{
            val definition=tools.definitions.first{it.name==name}
            return Json.parseToJsonElement(definition.executor.execute(args.toString()).content).jsonObject
        }
        suspend fun wait(job:JsonObject):VideoJob{
            val id=job.text("id");val result=withTimeout(180000){while(studio.status(id)?.status=="RUNNING")delay(50);studio.status(id)!!}
            assertEquals(result.message,"SUCCEEDED",result.status);return result
        }
        try{
            settings.setTtsBackend("qwen3-local");settings.setQwenTtsVoice("vivian")
            val created=tool("video_project_create",buildJsonObject{put("title","端侧视频制作真机样例");put("request","中文逐句配音，Canvas画面与真实音轨对齐，验证清理后可重新导出")})
            val id=created.text("id");fun projectArgs()=buildJsonObject{put("project",id)}
            tool("video_script_write",buildJsonObject{put("project",id);put("sentences",JsonArray(listOf(JsonPrimitive("这是一段端侧制作的视频。"),JsonPrimitive("这一句验证逐句录音导入与时间对齐。"))))})
            val draft=studio.store.get(id);assertFalse(draft.confirmed)
            try{tool("video_narrate",buildJsonObject{put("project",id);put("sentence","s1")});fail("Unconfirmed narration must not start")}catch(expected:IllegalStateException){assertTrue(expected.message.orEmpty().contains("SCRIPT_CONFIRMATION_REQUIRED"))}
            assertTrue(File(draft.path,"audio/takes").listFiles().orEmpty().isEmpty())
            studio.store.confirmFromUi(id,draft.revision,draft.scriptDigest)
            wait(tool("video_narrate",buildJsonObject{put("project",id);put("sentence","s1")}))
            val recording=studio.recordingTarget(id,"s2")
            val source=studio.store.use(id){fresh("audio/takes","wav")}
            val n=48000;val bytes=ByteBuffer.allocate(44+n*2).order(ByteOrder.LITTLE_ENDIAN)
            bytes.put("RIFF".toByteArray());bytes.putInt(36+n*2);bytes.put("WAVEfmt ".toByteArray());bytes.putInt(16);bytes.putShort(1);bytes.putShort(1);bytes.putInt(48000);bytes.putInt(96000);bytes.putShort(2);bytes.putShort(16);bytes.put("data".toByteArray());bytes.putInt(n*2)
            repeat(n){bytes.putShort((kotlin.math.sin(it*880.0*2*Math.PI/48000)*6000).toInt().toShort())};source.writeBytes(bytes.array())
            VideoAudio.encodeAac(source,recording)
            val importJob=studio.importRecording(id,"s2",recording);wait(importJob.json())
            wait(tool("video_audio_merge",projectArgs()))
            val merged=studio.store.get(id);assertTrue(merged.durationUs>1000000);assertTrue(merged.sentences[1].startUs>merged.sentences[0].endUs)
            wait(tool("video_frames",projectArgs()))
            val rendered=wait(tool("video_render",projectArgs()));val firstMovie=File(rendered.files.single());assertTrue(firstMovie.isFile)
            val verified=tool("video_review",projectArgs());val video=verified.getValue("tracks").jsonArray.map{it.jsonObject}.first{it.text("mime")=="video/avc"}
            assertEquals(1920,video.number("width").toInt());assertEquals(1080,video.number("height").toInt());assertEquals(merged.format.frames(merged.durationUs),video.number("frames"));assertTrue(video.flag("frameClockMatches"))
            val preview=tool("video_cleanup_preview",projectArgs());assertTrue(preview.flag("cleanupPending"))
            val fullAudio=studio.store.use(id){file(load().text("audioTrack"))};assertTrue(fullAudio.isFile)
            studio.store.cleanupFromUi(id,true)
            assertTrue(firstMovie.isFile);assertTrue(fullAudio.isFile);assertTrue(recording.isFile);assertTrue(File(draft.path,"code/scene.js").isFile)
            val rerendered=wait(tool("video_render",projectArgs()));val final=File(rerendered.files.single());assertTrue(final.isFile);assertNotEquals(firstMovie.path,final.path)
            studio.store.cleanupFromUi(id,false)
            final.copyTo(File(acceptance,"studio-demo.mp4"),overwrite=true)
            verified.toString().let{File(acceptance,"workflow-verification.json").writeText(it)}
            File(acceptance,"workflow-metrics.txt").writeText("project=$id\nprojectPath=${draft.path}\nscriptApprovalEnforced=true\nrealLocalTts=true\nrecordingImport=true\nrecordingIsSynthetic=true\nframes=${video.number("frames")}\ncleanupPreservesSources=true\nreexportAfterCleanup=true\noutput=${final.path}\n")
        }finally{
            if(studio.busy)studio.cancel()
            withContext(NonCancellable){settings.setTtsBackend(before.ttsBackend);settings.setQwenTtsVoice(before.qwenTtsVoice)}
        }
        Unit
    }
}
