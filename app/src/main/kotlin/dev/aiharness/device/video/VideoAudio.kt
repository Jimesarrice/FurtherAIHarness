package dev.aiharness.device.video

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class AudioInfo(val sampleRate:Int,val channels:Int,val samples:Long){val durationUs get()=samples*1_000_000/sampleRate}
internal data class AudioSpan(val startUs:Long,val endUs:Long)

/** No network or subprocesses: platform decoders, streaming PCM resampling and AAC encoding. */
internal object VideoAudio{
    private const val RATE=VideoSfx.RATE
    private data class Wave(val info:AudioInfo,val offset:Long,val bytes:Long,val encoding:Int,val bits:Int)
    private fun wave(file:File):Wave=RandomAccessFile(file,"r").use{r->
        fun tag():String=ByteArray(4).also{r.readFully(it)}.toString(Charsets.US_ASCII)
        fun u16()=java.lang.Short.toUnsignedInt(java.lang.Short.reverseBytes(r.readShort()))
        fun u32()=java.lang.Integer.toUnsignedLong(Integer.reverseBytes(r.readInt()))
        require(tag()=="RIFF");u32();require(tag()=="WAVE")
        var rate=0;var channels=0;var encoding=0;var bits=0
        while(r.filePointer+8<=r.length()){
            val kind=tag();val size=u32();val start=r.filePointer;require(start+size<=r.length()){"WAV chunk超出文件"}
            if(kind=="fmt "){require(size>=16);encoding=u16();channels=u16();rate=u32().toInt();u32();u16();bits=u16()}
            if(kind=="data"){
                require(rate in 8000..192000 && channels in 1..8 && ((encoding==1 && bits==16)||(encoding==3 && bits==32))){"仅支持PCM16/Float32 WAV"}
                require(size%(channels*(bits/8))==0L)
                return@use Wave(AudioInfo(rate,channels,size/(channels*(bits/8))),start,size,encoding,bits)
            }
            r.seek(start+size+(size%2))
        }
        error("WAV没有data块")
    }
    fun info(wav:File):AudioInfo=wave(wav).info
    private class Sink(file:File, val rate: Int = RATE):AutoCloseable{
        private val out=RandomAccessFile(file,"rw");var samples=0L;private set
        private val buffer=ByteBuffer.allocate(32768).order(ByteOrder.LITTLE_ENDIAN)
        init{require(!file.exists() || file.length()==0L){"输出音频已存在"};out.setLength(44);out.seek(44)}
        fun sample(value:Float){if(buffer.remaining()<2)flush();buffer.putShort((value.coerceIn(-1f,1f)*32767).toInt().toShort());samples++}
        fun pcm(bytes:ByteArray,offset:Int,count:Int){flush();out.write(bytes,offset,count);samples+=count/2}
        private fun flush(){if(buffer.position()>0){out.write(buffer.array(),0,buffer.position());buffer.clear()}}
        override fun close(){try{flush();val size=samples*2;require(size<=0xfffffff0L)
            val h=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray());h.putInt((size+36).toInt());h.put("WAVEfmt ".toByteArray());h.putInt(16);h.putShort(1);h.putShort(1);h.putInt(rate);h.putInt(rate*2);h.putShort(2);h.putShort(16);h.put("data".toByteArray());h.putInt(size.toInt());out.seek(0);out.write(h.array());out.fd.sync()
        }finally{out.close()}}
    }
    private class Resample(val rate:Int,val sink:Sink,val maxSeconds:Int){
        private var input=0L;private var next=0.0;private var previous=0f
        fun append(value:Float){
            val v=if(value.isFinite())value.coerceIn(-1f,1f)else 0f
            while(next<=input.toDouble()){
                val fraction=if(input==0L)1.0 else (next-(input-1)).coerceIn(0.0,1.0)
                sink.sample((previous+(v-previous)*fraction).toFloat());next+=rate.toDouble()/sink.rate
            }
            previous=v;input++;check(sink.samples<=sink.rate.toLong()*maxSeconds){"音频超过${maxSeconds}秒上限"}
        }
        fun finish(){val target=(input*sink.rate+rate/2)/rate;while(sink.samples<target)sink.sample(previous)}
    }
    suspend fun normalize(input:File,outputWav:File,maxSeconds:Int=600,sampleRate:Int=RATE):AudioInfo{
        require(maxSeconds in 1..1800 && sampleRate in setOf(RATE,16_000))
        require(input.isFile && input.canonicalPath!=outputWav.canonicalPath)
        outputWav.parentFile!!.mkdirs();require(!outputWav.exists())
        var success=false
        try{
            Sink(outputWav,sampleRate).use{sink->
                val riff=RandomAccessFile(input,"r").use{it.length()>=12 && it.readInt()==0x52494646}
                if(riff){
                    val w=wave(input);val resample=Resample(w.info.sampleRate,sink,maxSeconds)
                    RandomAccessFile(input,"r").use{r->r.seek(w.offset);var remaining=w.bytes
                        val frameBytes=w.info.channels*(w.bits/8);val bytes=ByteArray((65536/frameBytes)*frameBytes)
                        while(remaining>0){currentCoroutineContext().ensureActive();val count=minOf(bytes.size.toLong(),remaining).toInt();r.readFully(bytes,0,count);remaining-=count
                            val b=ByteBuffer.wrap(bytes,0,count).order(ByteOrder.LITTLE_ENDIAN)
                            while(b.remaining()>=frameBytes){var sum=0f;repeat(w.info.channels){sum+=if(w.encoding==3)b.float else b.short/32768f};resample.append(sum/w.info.channels)}
                        }
                    };resample.finish()
                }else decode(input,sink,maxSeconds)
                require(sink.samples>0){"音频没有可解码样本"}
            }
            success=true;return info(outputWav)
        }finally{if(!success)outputWav.delete()}
    }
    private suspend fun decode(input:File,sink:Sink,maxSeconds:Int){
        val extractor=MediaExtractor();var codec:MediaCodec?=null
        try{
            extractor.setDataSource(input.path)
            val track=(0 until extractor.trackCount).firstOrNull{extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")}?:error("找不到音频轨道")
            extractor.selectTrack(track);val format=extractor.getTrackFormat(track)
            codec=MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!);codec.configure(format,null,null,0);codec.start()
            var end=false;var done=false;var outputFormat=format;var resample:Resample?=null;var idle=System.nanoTime()
            val info=MediaCodec.BufferInfo()
            while(!done){currentCoroutineContext().ensureActive();var progressed=false
                if(!end){val index=codec.dequeueInputBuffer(10000);if(index>=0){val buffer=codec.getInputBuffer(index)!!;val size=extractor.readSampleData(buffer,0)
                    if(size<0){codec.queueInputBuffer(index,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);end=true}else{codec.queueInputBuffer(index,0,size,extractor.sampleTime.coerceAtLeast(0),0);extractor.advance()};progressed=true}}
                when(val index=codec.dequeueOutputBuffer(info,10000)){
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED->outputFormat=codec.outputFormat
                    else->if(index>=0){
                        if(info.size>0){
                            val rate=outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE);val channels=outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            require(rate in 8000..192000 && channels in 1..8)
                            if(resample==null)resample=Resample(rate,sink,maxSeconds)else check(resample.rate==rate){"不支持中途改变采样率"}
                            val encoding=if(outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)else AudioFormat.ENCODING_PCM_16BIT
                            require(encoding==AudioFormat.ENCODING_PCM_16BIT || encoding==AudioFormat.ENCODING_PCM_FLOAT){"不支持的解码PCM格式"}
                            val buffer=codec.getOutputBuffer(index)!!.order(ByteOrder.LITTLE_ENDIAN);buffer.position(info.offset);buffer.limit(info.offset+info.size)
                            val stride=channels*(if(encoding==AudioFormat.ENCODING_PCM_FLOAT)4 else 2);require(buffer.remaining()%stride==0)
                            while(buffer.remaining()>=stride){var sum=0f;repeat(channels){sum+=if(encoding==AudioFormat.ENCODING_PCM_FLOAT)buffer.float else buffer.short/32768f};resample.append(sum/channels)}
                        }
                        done=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0;codec.releaseOutputBuffer(index,false);progressed=true
                    }
                }
                if(progressed)idle=System.nanoTime()else check(System.nanoTime()-idle<30_000_000_000L){"音频解码超时"}
            };resample?.finish()
        }finally{runCatching{codec?.stop()};codec?.release();extractor.release()}
    }
    suspend fun merge(inputs:List<File>,outputWav:File,gapMs:Int=100):List<AudioSpan>{
        require(inputs.isNotEmpty() && inputs.size<=300 && gapMs in 0..3000 && !outputWav.exists())
        val spans=mutableListOf<AudioSpan>();outputWav.parentFile!!.mkdirs();var success=false
        try{Sink(outputWav).use{sink->
            inputs.forEachIndexed{i,file->
                currentCoroutineContext().ensureActive();val w=wave(file);require(w.info.sampleRate==RATE && w.info.channels==1 && w.bits==16 && w.encoding==1)
                val start=sink.samples*1_000_000/RATE
                RandomAccessFile(file,"r").use{r->r.seek(w.offset);var left=w.bytes;val b=ByteArray(65536);while(left>0){currentCoroutineContext().ensureActive();val count=minOf(b.size.toLong(),left).toInt();r.readFully(b,0,count);sink.pcm(b,0,count);left-=count}}
                spans+=AudioSpan(start,sink.samples*1_000_000/RATE)
                if(i<inputs.lastIndex)repeat(gapMs*RATE/1000){sink.sample(0f)}
                check(sink.samples<=RATE*1800L){"完整音轨超过30分钟"}
            }
        };success=true;return spans}finally{if(!success)outputWav.delete()}
    }
    data class MixedTrack(val wav:File,val effects:List<VideoSfx.Placement>)

    /** With no recipe, use the original narration bytes, without even reopening the WAV. */
    suspend fun mix(narration:File,recipe:VideoSfx.Recipe?,sentenceStartsUs:Map<String,Long>,newWav:()->File):MixedTrack {
        if(recipe==null)return MixedTrack(narration,emptyList())
        val w=wave(narration)
        require(w.info.sampleRate==RATE && w.info.channels==1 && w.bits==16 && w.encoding==1)
        val coroutine=currentCoroutineContext()
        val mix=VideoSfx.Mix.render(recipe,sentenceStartsUs,w.info.samples){coroutine.ensureActive()}
        if(mix.placements.isEmpty())return MixedTrack(narration,emptyList())
        val outputWav=newWav()
        require(!outputWav.exists() && narration.canonicalPath!=outputWav.canonicalPath)
        var success=false
        try{Sink(outputWav).use{sink->
            RandomAccessFile(narration,"r").use{r->
                r.seek(w.offset)
                val data=ByteArray(8192)
                val pcm=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                val buffer=FloatArray(data.size/2)
                var start=0L
                while(start<w.info.samples){
                    coroutine.ensureActive()
                    val count=minOf(buffer.size.toLong(),w.info.samples-start).toInt()
                    r.readFully(data,0,count*2)
                    pcm.rewind()
                    repeat(count){buffer[it]=pcm.short/32767f}
                    mix.addTo(start,buffer,count)
                    repeat(count){sink.sample(VideoSfx.softLimit(buffer[it]))}
                    start+=count
                }
            }
        };success=true
        }finally{if(!success)outputWav.delete()}
        return MixedTrack(outputWav,mix.placements)
    }

    suspend fun encoderDelay(originalWav:File,decodedWav:File):Int{
        val a=wave(originalWav);val b=wave(decodedWav)
        require(a.info.sampleRate==RATE && b.info.sampleRate==RATE && a.info.channels==1 && b.info.channels==1 && a.bits==16 && b.bits==16)
        fun read(file:File,offset:Long,start:Long,count:Int):FloatArray=RandomAccessFile(file,"r").use{r->
            r.seek(offset+start*2);val data=ByteArray(count*2);r.readFully(data);val buffer=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);FloatArray(count){buffer.short.toFloat()}
        }
        var start=0L;var active=false
        while(start<a.info.samples){currentCoroutineContext().ensureActive();val n=minOf(4096L,a.info.samples-start).toInt();val block=read(originalWav,a.offset,start,n)
            if(block.any{kotlin.math.abs(it)>8}){active=true;break};start+=n
        }
        if(!active)return 0
        val count=minOf(4096L,a.info.samples-start).toInt();require(count>=128){"音频太短，无法校验AAC延迟"}
        val maxLag=minOf(8192L,b.info.samples-start-count).toInt();require(maxLag>=0)
        val x=read(originalWav,a.offset,start,count);val y=read(decodedWav,b.offset,start,count+maxLag)
        val xx=x.sumOf{it.toDouble()*it};val prefix=DoubleArray(y.size+1)
        y.indices.forEach{prefix[it+1]=prefix[it]+y[it].toDouble()*y[it]}
        val xThreshold=maxOf(8f,x.maxOf{kotlin.math.abs(it)}*0.02f)
        val yThreshold=maxOf(8f,y.maxOf{kotlin.math.abs(it)}*0.02f)
        val onset=(y.indexOfFirst{kotlin.math.abs(it)>yThreshold}-x.indexOfFirst{kotlin.math.abs(it)>xThreshold}).coerceIn(0,maxLag)
        fun cosine(lag:Int):Double{var dot=0.0;for(i in x.indices)dot+=x[i].toDouble()*y[i+lag];val yy=prefix[lag+count]-prefix[lag];return if(yy>0 && xx>0)dot/kotlin.math.sqrt(xx*yy)else -1.0}
        fun score(lag:Int)=cosine(lag)-kotlin.math.abs(lag-onset)*0.000005
        var best=0;var confidence=-1.0
        for(lag in 0..maxLag step 8){if(lag%256==0)currentCoroutineContext().ensureActive();val s=score(lag);if(s>confidence){confidence=s;best=lag}}
        val rough=best
        for(lag in maxOf(0,rough-8)..minOf(maxLag,rough+8)){val s=score(lag);if(s>confidence){confidence=s;best=lag}}
        check(confidence>=0.65){"无法可靠校验AAC配音延迟，请保留工程后重试编码"}
        return best
    }
    suspend fun encodeAac(wav:File,outputM4a:File){
        val w=wave(wav);require(w.info.sampleRate==RATE && w.info.channels==1 && w.bits==16 && !outputM4a.exists())
        val format=MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,RATE,1).apply{setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC);setInteger(MediaFormat.KEY_BIT_RATE,192000);setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,16384)}
        val codec=MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer:MediaMuxer?=null;var started=false;var success=false
        try{
            outputM4a.parentFile!!.mkdirs();muxer=MediaMuxer(outputM4a.path,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            codec.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);codec.start()
            var track=-1;var ended=false;var done=false;var sent=0L;var packets=0L;var idle=System.nanoTime();val info=MediaCodec.BufferInfo()
            RandomAccessFile(wav,"r").use{r->r.seek(w.offset);var remaining=w.bytes
                while(!done){currentCoroutineContext().ensureActive();var progressed=false
                    if(!ended){val index=codec.dequeueInputBuffer(10000);if(index>=0){val buffer=codec.getInputBuffer(index)!!
                        val count=minOf(buffer.capacity().toLong(),remaining).toInt()/2*2
                        if(count==0){codec.queueInputBuffer(index,0,0,sent*1_000_000/RATE,MediaCodec.BUFFER_FLAG_END_OF_STREAM);ended=true}
                        else{val data=ByteArray(count);r.readFully(data);buffer.clear();buffer.put(data);codec.queueInputBuffer(index,0,count,sent*1_000_000/RATE,0);sent+=count/2;remaining-=count};progressed=true}}
                    when(val index=codec.dequeueOutputBuffer(info,10000)){
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED->{check(!started);track=muxer.addTrack(codec.outputFormat);muxer.start();started=true;progressed=true}
                        else->if(index>=0){if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0){check(started);val buffer=codec.getOutputBuffer(index)!!;buffer.position(info.offset);buffer.limit(info.offset+info.size)
                            // AAC-LC packets always cover 1024 samples; vendor EOS timestamps may add a false gap.
                            info.presentationTimeUs=packets*1024*1_000_000/RATE;packets++;muxer.writeSampleData(track,buffer,info)}
                            done=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0;codec.releaseOutputBuffer(index,false);progressed=true}
                    }
                    if(progressed)idle=System.nanoTime()else check(System.nanoTime()-idle<30_000_000_000L){"AAC编码超时"}
                }
            }
            check(started);muxer.stop();started=false;success=true
        }finally{runCatching{codec.stop()};codec.release();if(started)runCatching{muxer?.stop()};muxer?.release();if(!success)outputM4a.delete()}
    }
}
