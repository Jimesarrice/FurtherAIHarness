package dev.aiharness.device

import com.k2fsa.sherpa.onnx.*
import dev.aiharness.device.speech.openQwen3AsrRecognizer
import dev.aiharness.device.speech.qwen3AsrRepetitive
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.first
import kotlin.math.sqrt

data class MeetingUtterance(val startMs:Long,val endMs:Long,val speaker:String,val text:String)
/** Called by one serialized worker. Qwen3 is offline utterance inference, not token streaming. */
@Singleton
class MeetingSpeechEngine @Inject constructor(private val assets:SpeechAssets,private val online:AppOnlineAudioService,private val files:MeetingFiles,
    private val settings: dev.aiharness.core.data.settings.SettingsStore,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
){
    suspend fun canUploadAudio(): Boolean = settings.settings.first().allowsMeetingAudio()
    private var recognizer:OfflineRecognizer?=null
    private var diarizer:OfflineSpeakerDiarization?=null
    private var extractor:SpeakerEmbeddingExtractor?=null
    private fun loadRecognizer():OfflineRecognizer {
        recognizer?.let{return it};check(assets.ready(true)){"请先下载 Qwen3-ASR-1.7B"}
        return openQwen3AsrRecognizer(assets).also{recognizer=it}
    }
    private fun loadSpeakers(){
        if(diarizer!=null)return
        check(assets.ready(false)){"请先下载说话人区分模型"}
        val ec=SpeakerEmbeddingExtractorConfig(model=assets.file("speakers/embedding.onnx").path,numThreads=2)
        diarizer=openMeetingSpeakerDiarizer(assets.file("speakers/segmentation.onnx").path,ec)
        extractor=SpeakerEmbeddingExtractor(config=ec)
    }
    private fun speaker(id:String,a:FloatArray):String {
        if(a.size<16000)return "说话人未确定"
        val ex=extractor!!;val stream=ex.createStream()
        val vector=try{stream.acceptWaveform(a,16000);stream.inputFinished();if(!ex.isReady(stream))return "说话人未确定";ex.compute(stream)}finally{stream.release()}
        val meta=files.meta(id);val vectors=meta["voices"]?.jsonArray?.map{it.jsonArray.map{v->v.jsonPrimitive.float}.toFloatArray()}?.toMutableList()?:mutableListOf()
        fun cosine(b:FloatArray):Double {if(b.size!=vector.size)return -1.0;var dot=0.0;var x=0.0;var y=0.0;for(i in b.indices){dot+=b[i]*vector[i];x+=b[i]*b[i];y+=vector[i]*vector[i]};return dot/(sqrt(x*y)+1e-12)}
        val best=vectors.indices.maxByOrNull{cosine(vectors[it])}
        val index=if(best!=null && cosine(vectors[best])>=0.65)best else {if(vectors.size>=16)return "说话人未确定";vectors.add(vector);vectors.lastIndex}
        files.update(id,"voices" to buildJsonArray{vectors.forEach{v->add(buildJsonArray{v.forEach{add(it)}})}})
        return "说话人${index+1}"
    }
    suspend fun transcribe(id:String,pcm:ShortArray,local:Boolean):List<MeetingUtterance>{
        assets.prepareBundledSpeaker()
        loadSpeakers()
        val floats=FloatArray(pcm.size){pcm[it]/32768f}
        val turns=diarizer!!.process(floats)
        val result=mutableListOf<MeetingUtterance>()
        for(turn in turns){
            val start=(turn.start*16000).toInt().coerceIn(0,pcm.size);val end=(turn.end*16000).toInt().coerceIn(start,pcm.size)
            if(end-start<3200)continue
            val samples=floats.copyOfRange(start,end)
            val overlapping=turns.any{other->other!==turn && minOf(other.end,turn.end)-maxOf(other.start,turn.start)>0.1f}
            val who=speaker(id,samples)+(if(overlapping)"（重叠发言，需核对）" else "")
            val text=if(local){
                val r=loadRecognizer()
                fun decode(input:FloatArray):Pair<String,Boolean>{val s=r.createStream();return try{s.acceptWaveform(input,16000);r.decode(s);val answer=r.getResult(s);answer.text to qwen3AsrRepetitive(answer.text,answer.tokens.size)}finally{s.release()}}
                var answer=decode(samples)
                if(answer.second){
                    // Retry with acoustic context and silence padding; never publish a decoder repetition loop.
                    val left=(start-3200).coerceAtLeast(0);val right=(end+4800).coerceAtMost(pcm.size)
                    val padded=FloatArray(right-left+9600);floats.copyInto(padded,4800,left,right)
                    answer=decode(padded)
                }
                if(answer.second)"[此段识别异常，重复输出已过滤，请核对原始发言]" else answer.first
            }
                else {
                    check(canUploadAudio()) { context.getString(dev.aiharness.core.ui.R.string.s7_privacy_meeting_blocked) }
                    online.transcribe(PcmWav.encode(pcm.copyOfRange(start,end)),"utterance.wav","audio/wav")
                }
            if(text.isNotBlank())result+=MeetingUtterance(start*1000L/16000,end*1000L/16000,who,text.trim())
        }
        return result
    }
    fun release(){recognizer?.release();recognizer=null;diarizer?.release();diarizer=null;extractor?.release();extractor=null}
}

internal fun openMeetingSpeakerDiarizer(segmentationPath: String, embedding: SpeakerEmbeddingExtractorConfig) =
    OfflineSpeakerDiarization(config = OfflineSpeakerDiarizationConfig(
        segmentation = OfflineSpeakerSegmentationModelConfig(
            pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(model = segmentationPath), numThreads = 2,
        ),
        embedding = embedding,
        clustering = FastClusteringConfig(threshold = 0.65f),
    ))

object SpeechResultQuality {
    fun repetitive(text:String):Boolean {
        val words=text.trim().split(Regex("\\s+")).filter{it.isNotBlank()}
        if(words.size>=16 && words.groupingBy{it}.eachCount().values.maxOrNull()!!>words.size*0.6)return true
        val compact=text.filterNot{it.isWhitespace()}
        for(size in 1..12)if(compact.length>=size*10){val tail=compact.takeLast(size);if(compact.endsWith(tail.repeat(10)))return true}
        return false
    }
}

object PcmWav {
    fun encode(samples:ShortArray):ByteArray {
        val b=java.nio.ByteBuffer.allocate(44+samples.size*2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray());b.putInt(36+samples.size*2);b.put("WAVEfmt ".toByteArray());b.putInt(16);b.putShort(1);b.putShort(1);b.putInt(16000);b.putInt(32000);b.putShort(2);b.putShort(16);b.put("data".toByteArray());b.putInt(samples.size*2);samples.forEach{b.putShort(it)};return b.array()
    }
    fun decode(bytes:ByteArray):ShortArray {
        require(bytes.size>=44 && String(bytes,0,4)=="RIFF" && String(bytes,8,4)=="WAVE"){"需要 PCM WAV 音频"}
        val b=java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var pos=12;var bits=0;var channels=0;var rate=0
        while(pos+8<=bytes.size){val kind=String(bytes,pos,4);val size=b.getInt(pos+4);require(size>=0 && pos+8L+size<=bytes.size){"WAV 块损坏"}
            if(kind=="fmt "){require(size>=16 && b.getShort(pos+8).toInt()==1){"仅支持整数 PCM"};channels=b.getShort(pos+10).toInt();rate=b.getInt(pos+12);bits=b.getShort(pos+22).toInt()}
            if(kind=="data"){require(channels==1 && rate==16000 && bits in listOf(8,16)){"需要16kHz单声道PCM"};val start=pos+8
                return if(bits==8)ShortArray(size){((bytes[start+it].toInt().and(255)-128)*256).toShort()} else {require(size%2==0);ShortArray(size/2){b.getShort(start+it*2)}}}
            pos+=8+size+(size%2)
        };error("缺少WAV音频数据")
    }
}
