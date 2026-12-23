package com.musicstudiopro.sfz

import com.musicstudiopro.replacement.AlignedWav
import java.io.DataInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.*

/** Source-time alignment, not beat quantization. Analysis uses stereo energy
 * and high-frequency changes in 5ms bins; source anchors retain sample offsets.
 * BPM is a diagnostic only. Neither the WAV nor the MIDI is time-stretched. */
internal object DrumRhythmAlignment {
    private const val RATE=44100
    private const val GRID=200
    private const val MAX_SECONDS=3600
    private const val REFINE=1544L // 35ms
    private const val DUPLICATE=1764L // 40ms, only when same source anchor
    private const val MATCH=1764L // 40ms measurement window
    data class TempoWindow(val start:Long,val end:Long,val bpm:Double)
    data class Profile(val frames:Long,val onsets:LongArray,val tempos:List<TempoWindow>,val strengths:FloatArray=FloatArray(0),
                       val weakOnsets:LongArray=LongArray(0)) {
        val bpm:Double? get()=tempos.map{it.bpm}.sorted().let{if(it.isEmpty())null else it[it.size/2]}
    }
    data class Prediction(val frame:Long,val key:Int,val velocity:Int,val confidence:Float)
    data class Report(val original:Profile,val replacement:Profile,val referenceBpm:Double?,
                      val matched:Int,val p90ms:Double?,val incompatibleWindows:Int,
                      val matchedWindows:Int,val intervalP90ms:Double?=null,val firstOffsetMs:Double?=null) {
        val originalCoverage get()=matched.toDouble()/max(1,original.onsets.size)
        val replacementCoverage get()=matched.toDouble()/max(1,replacement.onsets.size)
        // A conservative acoustic check, not a guarantee of transcription or
        // articulation accuracy. If the check fails, only A/B is offered.
        val passed get()=original.frames==replacement.frames && matched>0 &&
            originalCoverage>=0.90 && replacementCoverage>=0.90 &&
            p90ms!=null && p90ms<=20.0 && incompatibleWindows==0 &&
            (intervalP90ms==null||intervalP90ms<=25.0) &&
            (firstOffsetMs==null||firstOffsetMs<=20.0)
        // A listening override is explicitly weaker than automatic approval.
        // Never offer it for empty, grossly shifted, or clearly tempo-mismatched audio.
        val manualEligible get()=original.frames==replacement.frames && matched>0 &&
            originalCoverage>=0.75 && replacementCoverage>=0.75 &&
            p90ms!=null && p90ms<=20.0 && incompatibleWindows==0 &&
            (intervalP90ms==null||intervalP90ms<=25.0) &&
            (firstOffsetMs==null||firstOffsetMs<=20.0)
        fun describe():String {
            fun bpm(v:Double?)=v?.let{String.format(Locale.US,"%.1f",it)}?:"uncertain"
            fun percent(v:Double)=String.format(Locale.US,"%.0f%%",v*100)
            val reference=referenceBpm?.let{ref->
                fun relation(value:Double?)=when{
                    value==null->"uncertain"
                    DrumRhythmAlignment.compatible(ref,value)->"consistent (including half/double)"
                    else->"differs"
                }
                "Song BPM (Inspect): "+bpm(ref)+" • original "+relation(original.bpm)+
                    " • replaced "+relation(replacement.bpm)+"\n"
            }?:"Song BPM (Inspect): unavailable — use Inspect Audio to compare.\n"
            return reference+"Original drum BPM: "+bpm(original.bpm)+" • Replaced: "+bpm(replacement.bpm)+"\n"+
                "Onsets matched: "+matched+"/"+original.onsets.size+" original ("+percent(originalCoverage)+") / "+
                matched+"/"+replacement.onsets.size+" replaced ("+percent(replacementCoverage)+")\n"+
                "90th percentile timing difference: "+(p90ms?.let{String.format(Locale.US,"%.1f ms",it)}?:"unavailable")+"\n"+
                "Hit-to-hit interval P90: "+(intervalP90ms?.let{String.format(Locale.US,"%.1f ms",it)}?:"unavailable")+"\n"+
                "First matched hit offset: "+(firstOffsetMs?.let{String.format(Locale.US,"%.1f ms",it)}?:"unavailable")+"\n"+
                "Tempo windows: "+if(matchedWindows==0)"uncertain (no reliable paired estimates)" else
                    "$matchedWindows compared, $incompatibleWindows disagree"
        }
    }
    fun validBpm(value:Double?)=value?.takeIf{it.isFinite()&&it in 30.0..300.0}
    private fun check(cancelled:()->Boolean){if(cancelled())throw CancellationException()}
    fun analyze(file:File,cancelled:()->Boolean={false}):Profile=analyze(file,null,cancelled)

    /** Instrument-weighted attack detector. The default legacy detector stays
     * available for strict residual isolation and prior regression checks.
     * Attack candidates are measured independently of MIDI/render events. */
    fun analyze(file:File,stemId:String?,cancelled:()->Boolean={false}):Profile {
        val frames=AlignedWav.frames(file)
        require(frames<=RATE.toLong()*MAX_SECONDS){"Rhythm validation supports tracks up to 60 minutes"}
        val count=((frames*GRID+RATE-1)/RATE).toInt()
        val flux=FloatArray(count)
        val anchors=IntArray(count)
        // Bounded memory; read canonical stereo PCM through a buffered stream.
        var prevL=0;var prevR=0
        var lowL=0.0;var lowR=0.0;var midL=0.0;var midR=0.0
        var prevEnergy=0.0;var prevHigh=0.0
        DataInputStream(file.inputStream().buffered(65536)).use { input->
            input.readFully(ByteArray(44))
            val buf=ByteArray(4*((RATE+GRID-1)/GRID))
            for(i in 0 until count){
                if(i%200==0)check(cancelled)
                val start=i.toLong()*RATE/GRID
                val end=min(frames,(i+1L)*RATE/GRID)
                val n=(end-start).toInt()
                if(n<=0)continue
                input.readFully(buf,0,n*4)
                fun pcm(j:Int)=((buf[j].toInt() and 255) or (buf[j+1].toInt() shl 8)).toShort().toInt()
                var energy=0.0;var high=0.0;var maxImpact=0;var peakFrame=0
                for(j in 0 until n){
                    val l=pcm(j*4);val r=pcm(j*4+2)
                    val broad=(abs(l)+abs(r))*0.5
                    val rawChange=(abs(l-prevL)+abs(r-prevR))*0.5
                    var amp=broad
                    var change=rawChange
                    if(stemId!=null){
                        // Two inexpensive band envelopes, no downmix cancellation.
                        lowL+=(l-lowL)*0.035;lowR+=(r-lowR)*0.035
                        midL+=(l-midL)*0.24;midR+=(r-midR)*0.24
                        val low=(abs(lowL)+abs(lowR))*0.5
                        val mid=(abs(midL-lowL)+abs(midR-lowR))*0.5
                        val treble=(abs(l-midL)+abs(r-midR))*0.5
                        amp=when(stemId){
                            "kick"->0.85*low+0.25*mid+0.10*broad
                            "snare"->0.75*mid+0.45*treble+0.15*broad
                            "toms"->0.65*low+0.55*mid+0.15*broad
                            "hh","cymbals","ride","crash"->0.9*treble+0.22*mid+0.10*broad
                            else->broad
                        }
                        change=when(stemId){"kick","toms"->0.25*rawChange;else->0.7*rawChange}
                    }
                    energy+=amp;high+=change
                    val impact=max(amp,change).toInt()
                    if(impact>maxImpact){maxImpact=impact;peakFrame=j}
                    prevL=l;prevR=r
                }
                energy/=n*32768.0; high/=n*32768.0
                // Positive changes, with a slowly decaying background to avoid
                // interpreting every oscillation or ringing tail as a new hit.
                flux[i]=(max(0.0,energy-prevEnergy*1.06)+1.4*max(0.0,high-prevHigh*1.06)).toFloat()
                val release=if(stemId==null)0.78 else 0.88
                prevEnergy=max(energy,prevEnergy*release)
                prevHigh=max(high,prevHigh*release)
                anchors[i]=(start+peakFrame).toInt()
            }
        }
        val prefix=DoubleArray(count+1)
        for(i in flux.indices)prefix[i+1]=prefix[i]+flux[i]
        val candidates=ArrayList<Int>()
        val weak=ArrayList<Int>()
        for(i in flux.indices){
            if(i%2000==0)check(cancelled)
            val lo=max(0,i-18);val hi=min(count,i+19)
            val background=(prefix[hi]-prefix[lo]-flux[i])/max(1,hi-lo-1)
            val localPeak=(i==0||flux[i]>flux[i-1])&&(i+1==count||flux[i]>=flux[i+1])
            var nearby=0f
            if(stemId!=null)for(k in lo until hi)nearby=max(nearby,flux[k])
            val floor=if(stemId==null)max(0.00012,background*2.4)
                else max(0.00012,max(background*2.7,nearby*0.055))
            // A second, lower-confidence list of independently observed local
            // attacks. No MIDI or expected timestamp is used in detection.
            // Used only for targeted verification of missed rendered hits,
            // never to invent original anchors or to delete strong extras.
            if(stemId!=null&&localPeak&&flux[i]>=max(0.00015,max(background*1.45,nearby*0.016))){
                val last=weak.lastOrNull()
                if(last!=null&&i-last<2){
                    if(flux[i]>flux[last])weak[weak.lastIndex]=i
                }else weak.add(i)
            }
            if(!localPeak||flux[i]<floor)continue
            // Resolve the strongest peak in a 15ms neighborhood; distinct
            // flams farther apart stay distinct.
            val last=candidates.lastOrNull()
            if(last!=null && i-last<3){
                if(flux[i]>flux[last])candidates[candidates.lastIndex]=i
            }else candidates.add(i)
        }
        val onsets=candidates.map{anchors[it].toLong()}.toLongArray()
        val tempos=ArrayList<TempoWindow>()
        // Use paired 12s windows to catch tempo variation. The local
        // autocorrelation is independent for each waveform. Do not use it to
        // move any notes. Ambiguous or weak periodicity is reported as such.
        val window=12*GRID
        var firstCandidate=0
        for(start in 0 until count step window){
            check(cancelled)
            val end=min(count,start+window);val length=end-start
            if(length<4*GRID)continue
            val signal=FloatArray(length)
            var hits=0
            while(firstCandidate<candidates.size && candidates[firstCandidate]<start)firstCandidate++
            var cursor=firstCandidate
            while(cursor<candidates.size){
                val p=candidates[cursor++]
                if(p>=end)break
                hits++
                for(d in -2..2){
                    val q=p-start+d
                    if(q in signal.indices)signal[q]=max(signal[q],1f-abs(d)*0.30f)
                }
            }
            if(hits<6)continue
            val first=GRID*60/240;val last=GRID*60/55
            val scores=DoubleArray(last+1)
            for(lag in first..last){
                var dot=0.0;var a=0.0;var b=0.0
                for(i in lag until length){
                    val x=signal[i].toDouble();val y=signal[i-lag].toDouble()
                    dot+=x*y;a+=x*x;b+=y*y
                }
                scores[lag]=if(a*b>0)dot/sqrt(a*b) else 0.0
            }
            val strongest=(first..last).maxOf{scores[it]}
            if(strongest<0.38)continue
            val lag=(first..last).firstOrNull{scores[it]>=strongest*0.94&&
                (it==first||scores[it]>=scores[it-1])&&(it==last||scores[it]>=scores[it+1])}?:continue
            tempos.add(TempoWindow(start.toLong()*RATE/GRID,min(frames,end.toLong()*RATE/GRID),60.0*GRID/lag))
        }
        return Profile(frames,onsets,tempos,candidates.map{flux[it]}.toFloatArray(),weak.map{anchors[it].toLong()}.toLongArray())
    }
    private fun closest(onsets:LongArray,frame:Long):Long?{
        if(onsets.isEmpty())return null
        val n=onsets.binarySearch(frame)
        if(n>=0)return onsets[n]
        val i=-n-1
        val a=onsets.getOrNull(i-1);val b=onsets.getOrNull(i)
        return when{a==null->b;b==null->a;frame-a<=b-frame->a;else->b}
    }
    fun refine(predictions:List<Prediction>,profile:Profile,cancelled:()->Boolean={false}):List<DrumMidi.Hit>{
        data class Hit(val p:Prediction,val at:Long,val anchor:Long?)
        val lastByKey=HashMap<Int,Int>()
        val keep=ArrayList<Hit>()
        for(p in predictions.sortedBy{it.frame}){
            check(cancelled)
            require(p.frame in 0 until profile.frames && p.key in 0..127 && p.velocity in 1..127 && p.confidence.isFinite())
            val anchor=closest(profile.onsets,p.frame)?.takeIf{abs(it-p.frame)<=REFINE}
            val next=Hit(p,anchor?:p.frame,anchor)
            val previousIndex=lastByKey[p.key]
            val previous=previousIndex?.let{keep[it]}
            val duplicate=previous!=null && (
                (anchor!=null && anchor==previous.anchor && p.frame-previous.p.frame<=DUPLICATE) ||
                (anchor==null && previous.anchor==null && p.frame-previous.p.frame<529L))
            if(duplicate && previous!=null){
                if(next.p.confidence>previous.p.confidence){
                    // Keep one same-class detection at this source transient.
                    // Never remove different classes or distinct source hits.
                    keep[requireNotNull(previousIndex)]=next
                }
            }else{
                lastByKey[p.key]=keep.size;keep.add(next)
            }
        }
        return keep.sortedBy{it.at}.map{DrumMidi.Hit(it.at.toDouble()/RATE,it.p.key,it.p.velocity)}
    }
    private fun compatible(a:Double,b:Double):Boolean =
        listOf(0.5,1.0,2.0).any{abs(a-b*it)/a<=0.05}
    fun compare(original:Profile,replacement:Profile,referenceBpm:Double?):Report{
        val a=original.onsets;val b=replacement.onsets
        val offsets=ArrayList<Long>();val intervals=ArrayList<Long>();var j=0
        var previousA=-2;var previousB=-2;var firstOffset:Double?=null
        for((ai,target) in a.withIndex()){
            while(j<b.size && b[j]<target-MATCH)j++
            if(j>=b.size||b[j]>target+MATCH)continue
            while(j+1<b.size && abs(b[j+1]-target)<abs(b[j]-target))j++
            if(abs(b[j]-target)<=MATCH){
                val offset=abs(b[j]-target)
                offsets.add(offset)
                if(firstOffset==null)firstOffset=offset*1000.0/RATE
                if(ai==previousA+1&&j==previousB+1)intervals.add(abs((a[ai]-a[previousA])-(b[j]-b[previousB])))
                previousA=ai;previousB=j;j++
            }
        }
        offsets.sort()
        val p90=if(offsets.isEmpty())null else offsets[(ceil(offsets.size*0.90).toInt()-1).coerceAtLeast(0)]*1000.0/RATE
        var checked=0;var disagree=0
        for(w in original.tempos){
            val other=replacement.tempos.firstOrNull{it.start==w.start&&it.end==w.end}?:continue
            checked++
            if(!compatible(w.bpm,other.bpm))disagree++
        }
        intervals.sort()
        val interval=if(intervals.isEmpty())null else intervals[(ceil(intervals.size*0.90).toInt()-1).coerceAtLeast(0)]*1000.0/RATE
        return Report(original,replacement,validBpm(referenceBpm),offsets.size,p90,disagree,checked,interval,firstOffset)
    }
}
