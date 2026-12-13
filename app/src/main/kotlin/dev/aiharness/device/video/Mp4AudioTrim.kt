package dev.aiharness.device.video

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** ISO BMFF edit list: skip AAC priming and expose the exact narration duration.
 * Append a new moov and mark the old one free; mdat and its absolute chunk offsets never move.
 */
internal object Mp4AudioTrim{
    private data class Box(val kind:String,val bytes:ByteArray){val payload get()=bytes.copyOfRange(8,bytes.size)}
    private fun int(b:ByteArray,at:Int)=ByteBuffer.wrap(b,at,4).order(ByteOrder.BIG_ENDIAN).int
    private fun uint(b:ByteArray,at:Int)=Integer.toUnsignedLong(int(b,at))
    private fun long(b:ByteArray,at:Int)=ByteBuffer.wrap(b,at,8).order(ByteOrder.BIG_ENDIAN).long
    private fun pack(kind:String,payload:ByteArray)=ByteBuffer.allocate(payload.size+8).order(ByteOrder.BIG_ENDIAN).putInt(payload.size+8).put(kind.toByteArray(Charsets.US_ASCII)).put(payload).array()
    private fun boxes(data:ByteArray):List<Box>{
        val result=mutableListOf<Box>();var at=0
        while(at<data.size){require(at+8<=data.size);val size=uint(data,at).toInt();require(size>=8 && at+size<=data.size);result+=Box(data.copyOfRange(at+4,at+8).toString(Charsets.US_ASCII),data.copyOfRange(at,at+size));at+=size}
        return result
    }
    private fun join(boxes:List<Box>)=ByteArrayOutputStream().apply{boxes.forEach{write(it.bytes)}}.toByteArray()
    private fun duration(box:Box):Long{
        val version=box.bytes[8].toInt();val offset=if(box.kind=="tkhd"){if(version==1)36 else 28}else{if(version==1)32 else 24}
        return if(version==1)long(box.bytes,offset)else uint(box.bytes,offset)
    }
    private fun withDuration(box:Box,value:Long):Box{
        val bytes=box.bytes.copyOf();val version=bytes[8].toInt();val offset=if(box.kind=="tkhd"){if(version==1)36 else 28}else{if(version==1)32 else 24}
        val b=ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        if(version==1)b.putLong(offset,value)else{require(value in 0..0xffffffffL);b.putInt(offset,value.toInt())}
        return Box(box.kind,bytes)
    }
    private fun scale(box:Box)=uint(box.bytes,if(box.bytes[8].toInt()==1)28 else 20)
    fun apply(file:File,delaySamples:Int,sourceDurationUs:Long){
        require(delaySamples in 0..8192 && sourceDurationUs>0)
        RandomAccessFile(file,"rw").use{r->
            var position=0L;var moovAt=-1L;var moovBytes:ByteArray?=null
            while(position+8<=r.length()){
                r.seek(position);var size=Integer.toUnsignedLong(r.readInt());val type=ByteArray(4).also{r.readFully(it)}.toString(Charsets.US_ASCII);var header=8
                if(size==1L){size=r.readLong();header=16}else if(size==0L)size=r.length()-position
                require(size>=header && position+size<=r.length())
                if(type=="moov"){require(header==8 && size<=16*1024*1024);moovAt=position;moovBytes=ByteArray(size.toInt()-8).also{r.readFully(it)};break};position+=size
            }
            check(moovAt>=0 && moovBytes!=null){"MP4 missing moov"}
            val children=boxes(moovBytes!!);val mvhd=children.first{it.kind=="mvhd"};val movieScale=scale(mvhd)
            val wanted=(sourceDurationUs*movieScale+500000)/1000000
            var audioFound=false
            val updated=children.map{box->if(box.kind!="trak")box else{
                val track=boxes(box.payload);val mdia=track.first{it.kind=="mdia"};val media=boxes(mdia.payload)
                val hdlr=media.first{it.kind=="hdlr"}
                if(hdlr.bytes.copyOfRange(16,20).toString(Charsets.US_ASCII)!="soun")box else{
                    check(!audioFound);audioFound=true
                    val audioScale=scale(media.first{it.kind=="mdhd"});val skip=delaySamples.toLong()*audioScale/48000
                    val mediaDuration=duration(media.first{it.kind=="mdhd"})
                    require(skip+(sourceDurationUs*audioScale/1000000)<=mediaDuration+1024){"音轨缺少尾部样本"}
                    val edit=ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN).putInt(0x01000000).putInt(1).putLong(wanted).putLong(skip).putShort(1).putShort(0).array()
                    val edts=Box("edts",pack("edts",pack("elst",edit)))
                    val newTrack=track.filter{it.kind!="edts"}.map{if(it.kind=="tkhd")withDuration(it,wanted)else it}+edts
                    Box("trak",pack("trak",join(newTrack)))
                }
            }}
            check(audioFound)
            val longest=updated.filter{it.kind=="trak"}.maxOf{duration(boxes(it.payload).first{b->b.kind=="tkhd"})}
            val final=pack("moov",join(updated.map{if(it.kind=="mvhd")withDuration(it,longest)else it}))
            r.seek(r.length());r.write(final);r.fd.sync();r.seek(moovAt+4);r.write("free".toByteArray());r.fd.sync()
        }
    }
}
