package dev.aiharness.ui.settings

import android.content.Context
import android.app.ActivityManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.aiharness.BuildConfig
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.InfoRow
import dev.aiharness.core.ui.components.NavRow
import kotlinx.coroutines.CancellationException
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.device.*
import javax.inject.Inject
import kotlinx.coroutines.launch

@HiltViewModel
class MeetingModelsViewModel @Inject constructor(
    @ApplicationContext val context:Context,
    val assets:SpeechAssets,
    val recorder:MeetingRecorder,
    val speech:MeetingSpeechEngine,
    val db:dev.aiharness.core.data.db.AiHarnessDatabase,
    val localModels:AppLocalChatModelSource,
):ViewModel(){
    val prefs=context.getSharedPreferences("meeting-model-onboarding",Context.MODE_PRIVATE)
    fun recommended():DownloadableModel? {val info=ActivityManager.MemoryInfo();context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return DownloadCatalog.byId(if(info.totalMem>=8L*1024*1024*1024)"qwen3.5-4b-q4km" else "qwen3.5-2b-q4km")}
    fun decide(step:Int){check(prefs.edit().putInt("step",step).commit())}
    suspend fun testAudio(path:String,local:Boolean=true):String=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){
        check(recorder.available(local)){"请先配置对应语音供应商或本地 ASR，并下载说话人模型"}
        check(!dev.aiharness.core.engine.LocalInferenceGuard.meetingActive){"请先停止会议"}
        dev.aiharness.core.engine.LocalInferenceGuard.prepare(local=false)
        dev.aiharness.core.engine.LocalInferenceGuard.beginMeeting()
        try{
            if(!dev.aiharness.core.engine.LocalInferenceGuard.concurrentAllowed)localModels.unloadForMeeting()
            val id=java.util.UUID.randomUUID().toString()
            val now=System.currentTimeMillis()
            db.sessionDao().insert(dev.aiharness.core.data.db.SessionEntity(id=id,assistantId=null,title="ASR验收",modelRef=null,createdAt=now,updatedAt=now))
            recorder.files.create(id)
            recorder.files.update(id,"local" to kotlinx.serialization.json.JsonPrimitive(local))
            val source=java.io.File(path);check(source.isFile && source.length()<=8*1024*1024){"需要8MB以内16kHz单声道PCM WAV"}
            val decoded=dev.aiharness.device.PcmWav.decode(source.readBytes())
            val all=if(local)decoded else decoded.copyOfRange(0,minOf(decoded.size,160000))
            val result=StringBuilder();val start=System.currentTimeMillis()
            for(offset in all.indices step 160000){
                val turns=speech.transcribe(id,all.copyOfRange(offset,minOf(all.size,offset+160000)),local)
                val text=turns.joinToString("\n"){"[${offset/16+it.startMs}ms] ${it.speaker}：${it.text}"}
                recorder.files.append(id,"test-$offset",text);recorder.files.project(id);result.append(text).append('\n')
            }
            check(result.isNotBlank()){"未得到语音转写结果"}
            val report="${if(local)"Qwen3-ASR-1.7B" else "在线 ASR"} 真机音频验收\nwall_ms=${System.currentTimeMillis()-start}\naudio_ms=${all.size/16}\n${result}"
            java.io.File(context.filesDir,if(local)"meeting-asr-acceptance.txt" else "meeting-online-asr-acceptance.txt").writeText(report)
            android.util.Log.i("AIH-MEETING",report)
            report
        }finally{speech.release();dev.aiharness.core.engine.LocalInferenceGuard.endMeeting()}
    }
}

@Composable
internal fun MeetingModelOnboarding(vm: MeetingModelsViewModel, onNavigate: (String) -> Unit) {
    var step by remember{mutableIntStateOf(vm.prefs.getInt("step",0))}
    fun next(value:Int){vm.decide(value);step=value}
    if(step>=2)return
    val model=vm.recommended() ?: return
    AlertDialog(onDismissRequest={next(step+1)},title={Text(if(step==0)"下载本地会议转写模型？" else "下载本地聊天模型？")},text={Text(if(step==0)
        stringResource(R.string.settings_p1_meeting_asr_onboarding)
        else stringResource(R.string.settings_p1_meeting_chat_onboarding, model.displayName, formatBytes(model.sizeBytes)))},
        confirmButton={TextButton(onClick={val target = if (step == 0) SpeechAssets.ModelPack.ASR.target else model.id; next(2); onNavigate(modelDownloadsRoute(target))}){Text(stringResource(R.string.s7_model_downloads))}},
        dismissButton={TextButton(onClick={next(step+1)}){Text("暂不下载")}})
}

@Composable
internal fun MeetingSpeechModelSections(onNavigate: (String) -> Unit, vm: MeetingModelsViewModel = hiltViewModel()) {
    val scope = rememberCoroutineScope()
    var editPath by remember { mutableStateOf(false) }
    var importPath by remember { mutableStateOf("/storage/emulated/0/Download/AIH-meeting-models") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val asrReady = speechPackReady(vm.assets, SpeechAssets.ModelPack.ASR)
    val speakersReady = speechPackReady(vm.assets, SpeechAssets.ModelPack.SPEAKERS)
    val streamingReady = speechPackReady(vm.assets, SpeechAssets.ModelPack.STREAMING)
    val senseVoiceReady = speechPackReady(vm.assets, SpeechAssets.ModelPack.SENSEVOICE)
    val vadReady = speechPackReady(vm.assets, SpeechAssets.ModelPack.VAD)

    fun perform(progress: String, action: suspend () -> String) {
        if (busy) return
        busy = true
        message = progress
        scope.launch {
            try { message = action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: e.javaClass.simpleName }
            finally { busy = false }
        }
    }
    GroupedSection(stringResource(R.string.s7_group_speech)) {
        row { ModelDownloadLink(SpeechAssets.ModelPack.ASR.target, onNavigate, stringResource(R.string.s7_model_asr), asrReady) }
        row { ModelDownloadLink(SpeechAssets.ModelPack.SPEAKERS.target, onNavigate, stringResource(R.string.s7_model_speakers), speakersReady) }
        row { ModelDownloadLink(SpeechAssets.ModelPack.STREAMING.target, onNavigate, stringResource(R.string.s7_model_streaming), streamingReady) }
        row { ModelDownloadLink(SpeechAssets.ModelPack.SENSEVOICE.target, onNavigate, stringResource(R.string.s7_model_sensevoice), senseVoiceReady) }
        row { ModelDownloadLink(SpeechAssets.ModelPack.VAD.target, onNavigate, stringResource(R.string.s7_model_vad), vadReady) }
    }
    val importTitle = if (BuildConfig.DEBUG) R.string.settings_p1_meeting_import_title else dev.aiharness.R.string.speech_model_import_title
    val importHint = if (BuildConfig.DEBUG) R.string.settings_p1_meeting_import_hint else dev.aiharness.R.string.speech_model_import_hint
    GroupedSection(stringResource(importTitle), stringResource(importHint)) {
        row { NavRow("从已授权目录导入语音模型", importPath) { if (!busy) editPath = true } }
        row { SettingsAction("校验并导入目录", !busy) {
            perform("导入并校验中…") { vm.assets.importVerified(java.io.File(importPath)); "导入完成" }
        } }
        if (BuildConfig.DEBUG) {
            row { SettingsAction("使用目录中的 test.wav 验收本地 ASR", !busy) {
                perform("原生语音验收中…") { vm.testAudio("$importPath/test.wav") }
            } }
            row { SettingsAction("上传 test.wav 前10秒验收在线 ASR", !busy) {
                perform("在线语音验收中…") { vm.testAudio("$importPath/test.wav", local = false) }
            } }
        }
        if (message.isNotBlank()) row { Text(message, Modifier.padding(dev.aiharness.core.ui.theme.Tokens.spaceLg)) }
    }
    if (editPath) SettingsTextEditor("从已授权目录导入语音模型", importPath,
        requireNonBlank = true, onDismiss = { editPath = false }) { importPath = it; editPath = false }
}
