package com.musicstudiopro.replacement

import com.musicstudiopro.portable.VolumeFader
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import kotlin.math.roundToInt

/** The same sample math for the live AudioTrack and the exported WAV.
 * One fixed master scale is computed for the chosen inputs at the maximum
 * independent fader setting; changing a fader never renormalizes other stems.
 */
internal class FaderMixPlan private constructor(val inputs:List<Input>,val frames:Long,val scale:Double) {
    data class Input(val id:String,val file:File,val offset:Int=44,val trim:Float=1f,val pan:Float=0f)
    companion object {
        const val BLOCK=1024
        private const val PEAK=29203.0
        // Slightly above +24 dB; guarantees safe output throughout the range.
        private const val MAX_LINEAR=16f
        fun prepare(inputs:List<Input>,frames:Long,cancelled:()->Boolean={false},progress:(Double)->Unit={}):FaderMixPlan {
            require(frames in 1..1073741814L&&inputs.isNotEmpty()&&inputs.size<=128)
            require(inputs.map{it.id}.distinct().size==inputs.size)
            require(inputs.all{it.offset in setOf(0,44)&&it.file.isFile&&it.file.length()==it.offset+frames*4&&
                it.trim.isFinite()&&it.trim in .125f..32f&&it.pan.isFinite()&&it.pan in -1f..1f&&
                (it.offset==0||AlignedWav.valid(it.file,44100,frames))})
            var peak=0.0
            val base=FaderMixPlan(inputs.toList(),frames,1.0)
            base.reader().use{r->
                val pos=DoubleArray(BLOCK*2);val neg=DoubleArray(BLOCK*2)
                var start=0L
                while(start<frames){
                    if(cancelled())throw CancellationException()
                    val n=minOf(BLOCK.toLong(),frames-start).toInt()
                    pos.fill(0.0);neg.fill(0.0)
                    r.forEachTrack(start,n){i,bytes->
                        val t=inputs[i];val left=1f-t.pan.coerceAtLeast(0f);val right=1f+t.pan.coerceAtMost(0f)
                        for(j in 0 until n*2){
                            val v=sample(bytes,j)*t.trim*(if(j%2==0)left else right)
                            if(v>=0)pos[j]+=v.toDouble() else neg[j]-=v.toDouble()
                        }
                    }
                    for(j in 0 until n*2)peak=maxOf(peak,MAX_LINEAR*maxOf(pos[j],neg[j]))
                    start+=n;progress(start.toDouble()/frames)
                }
            }
            return FaderMixPlan(inputs.toList(),frames,if(peak>PEAK)PEAK/peak else 1.0)
        }
        private fun sample(bytes:ByteArray,i:Int):Int {
            val k=i*2
            return ((bytes[k].toInt() and 255) or (bytes[k+1].toInt() shl 8)).toShort().toInt()
        }
    }
    fun commonScale(other:FaderMixPlan):FaderMixPlan=FaderMixPlan(inputs,frames,minOf(scale,other.scale))
    fun reader()=Reader()
    inner class Reader:AutoCloseable {
        private val files=ArrayList<RandomAccessFile>()
        private val bytes=ByteArray(BLOCK*4)
        private val sums=DoubleArray(BLOCK*2)
        init {
            try{inputs.forEach{files.add(RandomAccessFile(it.file,"r"))}}
            catch(t:Throwable){close();throw t}
        }
        internal fun forEachTrack(start:Long,count:Int,consume:(Int,ByteArray)->Unit){
            require(start>=0&&count in 1..BLOCK&&start+count<=frames)
            for(i in files.indices){
                val file=files[i];val position=inputs[i].offset+start*4
                if(file.filePointer!=position)file.seek(position)
                file.readFully(bytes,0,count*4)
                consume(i,bytes)
            }
        }
        fun read(start:Long,count:Int,gains:Map<String,Int>,output:ShortArray){
            require(output.size>=count*2)
            sums.fill(0.0)
            forEachTrack(start,count){i,data->
                val t=inputs[i];val gain=VolumeFader.linear(gains[t.id]?:VolumeFader.UNITY)
                val left=1f-t.pan.coerceAtLeast(0f);val right=1f+t.pan.coerceAtMost(0f)
                for(j in 0 until count*2){
                    sums[j]+=(sample(data,j)*t.trim*gain*(if(j%2==0)left else right)).toDouble()
                }
            }
            for(j in 0 until count*2)output[j]=(sums[j]*scale).roundToInt().coerceIn(-32768,32767).toShort()
        }
        override fun close(){files.forEach{runCatching{it.close()}};files.clear()}
    }
    fun writeWav(output:File,rate:Int,gains:Map<String,Int>,cancelled:()->Boolean={false},progress:(Double)->Unit={}){
        require(!output.exists()&&rate in 8000..96000)
        require(gains.values.all(VolumeFader::valid))
        val temp=File.createTempFile("fader-mix-",".part",output.absoluteFile.parentFile)
        try{
            DataOutputStream(temp.outputStream().buffered(65536)).use{out->
                fun le32(n:Long){repeat(4){out.writeByte((n shr (it*8)).toInt())}}
                fun le16(n:Int){out.writeByte(n);out.writeByte(n shr 8)}
                out.writeBytes("RIFF");le32(36+frames*4);out.writeBytes("WAVEfmt ");le32(16)
                le16(1);le16(2);le32(rate.toLong());le32(rate*4L);le16(4);le16(16)
                out.writeBytes("data");le32(frames*4)
                reader().use{r->
                    val block=ShortArray(BLOCK*2);val pcm=ByteArray(BLOCK*4);var at=0L
                    while(at<frames){
                        if(cancelled())throw CancellationException()
                        val n=minOf(BLOCK.toLong(),frames-at).toInt()
                        r.read(at,n,gains,block)
                        for(i in 0 until n*2){val v=block[i].toInt();pcm[i*2]=v.toByte();pcm[i*2+1]=(v shr 8).toByte()}
                        out.write(pcm,0,n*4);at+=n;progress(at.toDouble()/frames)
                    }
                }
            }
            if(cancelled())throw CancellationException()
            check(temp.renameTo(output)){"Cannot publish WAV"}
        }finally{temp.delete()}
    }
}
