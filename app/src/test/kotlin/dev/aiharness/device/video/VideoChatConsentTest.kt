package dev.aiharness.device.video

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.BuildConfig
import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.device.ApkProjectWorkspace
import dev.aiharness.device.CapabilityBroker
import dev.aiharness.device.ProjectStorageEnvironment
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],shadows=[ProjectStorageEnvironment::class])
class VideoChatConsentTest{
    private fun setup():Pair<VideoProjectStore,VideoChatConsent>{
        val app=ApplicationProvider.getApplicationContext<Application>()
        for(name in listOf("apk-project-workspace","video-studio-confirmations","video-chat-consent"))app.getSharedPreferences(name,0).edit().clear().commit()
        ProjectStorageEnvironment.permitted=true
        val store=VideoProjectStore(app,ApkProjectWorkspace(app,CapabilityBroker(app)))
        return store to VideoChatConsent(app,store,VideoChatInteraction())
    }
    private fun context(turn:String,text:String="文案确认，开始配音",session:String="chat-one")=ToolExecutionContext(session,turn,text)
    private fun args(p:VideoProject)=buildJsonObject{put("project",p.id);put("revision",p.revision);put("script_digest",p.scriptDigest);put("allow_dialog",false)}
    private suspend fun present(consent:VideoChatConsent,p:VideoProject,context:ToolExecutionContext)=consent.observe("video_script_review",args(p),buildJsonObject{},context)
    @Test fun confirmationNeedsAnEarlierOfferAndActualUserInTheSameSession()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val(store,consent)=setup();val p=store.script(store.create("对话确认","chat").id,listOf("第一句","第二句"))
        present(consent,p,context("turn-one","请写文案"))
        assertFailsWith<IllegalArgumentException>{consent.confirmScript(args(p),ToolExecutionContext())}
        assertFailsWith<IllegalStateException>{consent.confirmScript(args(p),context("turn-one"))}
        assertFailsWith<IllegalStateException>{consent.confirmScript(args(p),context("turn-two",session="other-chat"))}
        assertFailsWith<IllegalStateException>{consent.confirmScript(args(p),context("turn-two","先不要确认，修改第二句"))}
        assertFailsWith<IllegalStateException>{consent.confirmScript(args(p),context("turn-two"))}
        assertFailsWith<IllegalStateException>{consent.confirmScript(args(p),context("turn-two").copy(previousAssistantText="只展示了第一句"))}
        assertFalse(store.get(p.id).confirmed)
        // Typical LLM behavior: re-reading the same draft must retain its original offer.
        present(consent,p,context("turn-two"))
        assertTrue(consent.confirmScript(args(p),context("turn-two").copy(previousAssistantText=p.script)).confirmed)
        assertTrue(store.get(p.id).confirmed)
    }
    @Test fun changedDraftCannotReuseAUserReplyToThePreviousVersion()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val(store,consent)=setup();val first=store.script(store.create("版本确认","chat").id,listOf("原稿"))
        present(consent,first,context("one","写文案"))
        val changed=store.script(first.id,listOf("修改后的新稿"))
        assertFailsWith<IllegalArgumentException>{consent.confirmScript(args(first),context("two"))}
        present(consent,changed,context("two"))
        assertFailsWith<IllegalStateException>{consent.confirmScript(args(changed),context("two"))}
        assertFalse(store.get(first.id).confirmed)
        assertTrue(consent.confirmScript(args(changed),context("three").copy(previousAssistantText=changed.script)).confirmed)
    }
    @Test fun cleanupChoiceIsBoundToTheActualOutputAndExactGeneratedFiles()=runBlocking{
        assumeTrue("Requires sideload project storage", BuildConfig.SIDELOAD)
        val(store,consent)=setup();val p=store.create("对话清理","cleanup")
        val sources=listOf("code/scene.js","script/script.md","audio/takes/raw.m4a","audio/full.wav","exports/final.mp4")
        val generated=listOf("frames/key.png","audio/segments/s1.wav")
        store.use(p.id){(sources+generated).forEach{write(it,it.toByteArray())};generated.forEach{intermediate(it)};patch("output" to JsonPrimitive("exports/final.mp4"),"cleanupPending" to JsonPrimitive(true))}
        suspend fun preview(turn:String):String{
            val result=consent.observe("video_cleanup_preview",buildJsonObject{put("project",p.id)},buildJsonObject{},context(turn,"查看清理清单")).jsonObject
            return result.getValue("cleanup_confirmation").jsonObject.text("cleanup_digest")
        }
        fun cleanup(digest:String,choice:String="delete")=buildJsonObject{put("project",p.id);put("decision",choice);put("cleanup_digest",digest);put("allow_dialog",false)}
        val old=preview("one")
        assertFailsWith<IllegalStateException>{consent.cleanup(cleanup(old),context("two","不删除中间文件，保留全部"))}
        store.use(p.id){write("frames/key.png","changed file length".toByteArray())}
        assertFailsWith<IllegalArgumentException>{consent.cleanup(cleanup(old),context("two","清理中间文件"))}
        val next=preview("two")
        assertFailsWith<IllegalStateException>{consent.cleanup(cleanup(next),context("two","清理中间文件"))}
        consent.cleanup(cleanup(next,"keep"),context("three","保留全部").copy(previousAssistantText=p.title+"，是否清理中间文件？"))
        store.use(p.id){(sources+generated).forEach{assertTrue(file(it).isFile)};patch("cleanupPending" to JsonPrimitive(true))}
        val final=preview("four");consent.cleanup(cleanup(final),context("five","请清理中间文件").copy(previousAssistantText=p.title+"，是否清理中间文件？"))
        store.use(p.id){sources.forEach{assertTrue(file(it).isFile)};generated.forEach{assertFalse(file(it).exists())}}
    }
    @Test fun naturalLanguageRecognitionIsConservativeForNegationQuestionsAndConditionalRequests(){
        val(_,consent)=setup()
        for(text in listOf("文案确认，开始配音","确认这版文案","开始配音","可以"))assertTrue(consent.recognizes(text,"script"),text)
        for(text in listOf("不要确认文案","确认是什么意思？","如果没问题就确认","修改文案后再确认","不确认","模型说：确认文案"))assertFalse(consent.recognizes(text,"script"),text)
        for(text in listOf("不删除中间文件","不要清理中间文件","如果可以就删除中间文件","是否删除中间文件？"))assertFalse(consent.recognizes(text,"delete"),text)
        assertTrue(consent.recognizes("清理中间文件","delete"));assertTrue(consent.recognizes("不删除，保留全部","keep"))
        assertTrue(consent.recognizes("重试第二句配音","retry"));assertFalse(consent.recognizes("不要重试","retry"))
    }
}
