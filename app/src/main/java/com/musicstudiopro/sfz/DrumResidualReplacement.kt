package com.musicstudiopro.sfz

import com.musicstudiopro.replacement.AlignedWav
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Residual is a difference signal, not an instrument. Never replace it
 * wholesale or add another copy of a hit also present in a separated child.
 * Only isolated confident onsets with quiet boundaries are eligible. */
internal object DrumResidualReplacement {
    private const val RATE=44100
    private const val LEAD=882L // 20ms
    private const val TAIL=8820L // 200ms
    private const val EDGE=441 // 10ms
    private const val GUARD=1544L // 35ms
    data class Window(val start:Long,val end:Long,val hit:DrumMidi.Event)
    data class Plan(val frames:Long,val windows:List<Window>){
        init{
            require(windows.isNotEmpty()&&windows.all{it.start>=0&&it.end<=frames&&it.start<it.hit.frame&&it.hit.frame<it.end})
            require(windows.zipWithNext().all{(a,b)->a.end<=b.start})
        }
        fun events()=windows.flatMap{w->listOf(w.hit,DrumMidi.Event(min(w.hit.frame+2205,w.end-1),w.hit.note,0,false))}
    }
    private fun checkCancel(cancelled:()->Boolean){if(cancelled())throw CancellationException()}
    private fun countWithin(sorted:LongArray,start:Long,end:Long):Int {
        // Lower/upper bounds, including the two endpoints. No full-song scan per hit.
        fun lower(v:Long):Int{
            var l=0;var r=sorted.size
            while(l<r){val m=(l+r)/2;if(sorted[m]<v)l=m+1 else r=m}
            return l
        }
        return lower(end+1)-lower(start)
    }
    fun plan(source:File,profile:DrumRhythmAlignment.Profile,events:List<DrumMidi.Event>,
             siblings:List<DrumRhythmAlignment.Profile>,cancelled:()->Boolean={false}):Plan {
        require(profile.frames==AlignedWav.frames(source)&&siblings.isNotEmpty()&&siblings.all{it.frames==profile.frames})
        val hits=events.filter{it.on}.sortedBy{it.frame}
        val hitTimes=hits.map{it.frame}.toLongArray()
        val windows=ArrayList<Window>()
        val bytes=ByteArray(((LEAD+TAIL)*4).toInt())
        RandomAccessFile(source,"r").use{input->
            for(hit in hits){
                checkCancel(cancelled)
                val start=hit.frame-LEAD;val end=hit.frame+TAIL
                if(start<0||end>profile.frames||start<(windows.lastOrNull()?.end?:0))continue
                if(countWithin(hitTimes,start-GUARD,end+GUARD)!=1)continue
                if(countWithin(profile.onsets,hit.frame-882,hit.frame+882)!=1||
                    countWithin(profile.onsets,start-GUARD,end+GUARD)!=1)continue
                if(siblings.any{countWithin(it.onsets,start-GUARD,end+GUARD)>0})continue
                input.seek(44+start*4);input.readFully(bytes)
                var peak=0;var edgePeak=0
                for(i in 0 until bytes.size step 2){
                    val x=abs(((bytes[i].toInt() and 255) or (bytes[i+1].toInt() shl 8)).toShort().toInt())
                    peak=max(peak,x)
                    if(i<EDGE*4||i>=bytes.size-EDGE*4)edgePeak=max(edgePeak,x)
                }
                // Source must be appreciably above its boundaries; reject
                // continuous/nonquiet residual, not just clamp its volume.
                if(peak<256||edgePeak>min(96,max(12,(peak*0.02).toInt())))continue
                windows.add(Window(start,end,hit))
            }
        }
        require(windows.isNotEmpty()){"No confidently isolated residual drum hits. Keep original Drums Residual to avoid duplicate or lost sounds."}
        return Plan(profile.frames,windows)
    }
    /** Copy original outside windows byte for byte; crossfade only bounded
     * isolated replacements. The rendered tail cannot leak into other regions. */
    fun compose(original:File,rendered:File,dest:File,plan:Plan,cancelled:()->Boolean={false}):File {
        require(AlignedWav.valid(original,RATE,plan.frames)&&AlignedWav.valid(rendered,RATE,plan.frames))
        require(!dest.exists()&&original.canonicalFile!=dest.canonicalFile&&rendered.canonicalFile!=dest.canonicalFile)
        check(requireNotNull(dest.parentFile).usableSpace>=44+plan.frames*4+16L*1024*1024){"Insufficient residual render storage"}
        check(dest.createNewFile())
        try{
            original.inputStream().buffered().use{input->dest.outputStream().buffered().use{out->
                val bytes=ByteArray(65536)
                while(true){checkCancel(cancelled);val n=input.read(bytes);if(n<0)break;out.write(bytes,0,n)}
            }}
            RandomAccessFile(rendered,"r").use{wet->RandomAccessFile(dest,"rw").use{out->
                for(window in plan.windows){
                    checkCancel(cancelled)
                    val offset=44+window.start*4;val length=(window.end-window.start).toInt()
                    val a=ByteArray(length*4);val b=ByteArray(length*4)
                    out.seek(offset);out.readFully(a);wet.seek(offset);wet.readFully(b)
                    fun sample(x:ByteArray,i:Int)=((x[i].toInt() and 255) or (x[i+1].toInt() shl 8)).toShort().toInt()
                    for(i in 0 until length){
                        val w=min(1.0,min(i.toDouble()/EDGE,(length-1-i).toDouble()/EDGE))
                        for(c in 0..1){val j=i*4+c*2;val v=(sample(a,j)*(1-w)+sample(b,j)*w).roundToInt().coerceIn(-32768,32767)
                            a[j]=v.toByte();a[j+1]=(v shr 8).toByte()}
                    }
                    out.seek(offset);out.write(a)
                }
            }}
            checkCancel(cancelled)
            check(AlignedWav.valid(dest,RATE,plan.frames))
            return dest
        }catch(t:Throwable){dest.delete();throw t}
    }
}
