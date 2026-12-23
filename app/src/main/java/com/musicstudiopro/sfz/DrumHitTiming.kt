package com.musicstudiopro.sfz

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A frame-based, editable musical hit timeline. Source attacks are measured
 * independently from the SFZ render. Never quantize using BPM. */
internal object DrumHitTiming {
    private const val MATCH=1764L
    data class Hit(val id:Int,val frame:Long,val note:Int,val velocity:Int,
                   val original:Long?,val recovered:Boolean=false)
    data class Plan(val frames:Long,val anchors:LongArray,val hits:List<Hit>,val residual:Boolean=false,
                    val limits:Map<Int,LongRange> = emptyMap(),val excluded:Int=0) {
        val assigned get()=hits.mapNotNull{it.original}.toSet()
        val missing get()=assigned.let{used->anchors.count{it !in used}}
        val extra get()=hits.count{it.original==null}
        val lockedCount get()=hits.count{it.original==it.frame}
        fun lock():Plan=copy(hits=hits.map{hit->
            val at=hit.original
            if(at!=null && at in (limits[hit.id]?:(0L until frames)))hit.copy(frame=at) else hit
        }.sortedWith(compareBy<Hit>{it.frame}.thenBy{it.id}))
        fun move(id:Int,to:Long,anchorHint:Long?=null):Plan {
            val old=hits.firstOrNull{it.id==id}?:return this
            val range=limits[id]?:(0L until frames)
            val at=to.coerceIn(range.first,range.last)
            // Do not create two simultaneous triggers of the same MIDI key.
            if(hits.any{it.id!=id&&it.note==old.note&&it.frame==at})return this
            val anchor=anchorHint?.takeIf{!residual&&anchors.binarySearch(it)>=0&&hits.none{h->h.id!=id&&h.note==old.note&&h.original==it}}
                ?:old.original
            return copy(hits=hits.map{if(it.id==id)it.copy(frame=at,original=anchor)else it}.sortedWith(compareBy<Hit>{it.frame}.thenBy{it.id}))
        }
        fun add(at:Long,note:Int,velocity:Int):Plan {
            require(!residual&&anchors.binarySearch(at)>=0&&note in 0..127&&velocity in 1..127)
            if(hits.size>=250000||hits.any{it.note==note&&(it.original==at||it.frame==at)})return this
            val id=(hits.maxOfOrNull{it.id}?:-1)+1
            return copy(hits=(hits+Hit(id,at,note,velocity,at,true)).sortedWith(compareBy<Hit>{it.frame}.thenBy{it.id}))
        }
        fun remove(id:Int):Plan=if(residual||hits.size<=1)this else copy(hits=hits.filter{it.id!=id})
        fun events():List<DrumMidi.Event>{
            require(hits.map{it.frame to it.note}.toSet().size==hits.size){"Duplicate SFZ trigger at the same timestamp and note"}
            val events=ArrayList<DrumMidi.Event>()
            val previous=mutableMapOf<Int,Hit>()
            for(hit in hits.sortedBy{it.frame}){
                require(hit.frame in 0 until frames)
                previous.remove(hit.note)?.let{p->
                    val end=minOf(p.frame+2205L,hit.frame,limits[p.id]?.last?:frames-1)
                    if(end>p.frame)events.add(DrumMidi.Event(end,p.note,0,false))
                }
                events.add(DrumMidi.Event(hit.frame,hit.note,hit.velocity,true))
                previous[hit.note]=hit
            }
            for(p in previous.values){
                val end=minOf(p.frame+2205L,limits[p.id]?.last?:frames-1,frames-1)
                if(end>p.frame)events.add(DrumMidi.Event(end,p.note,0,false))
            }
            return events.sortedWith(compareBy<DrumMidi.Event>{it.frame}.thenBy{it.on})
        }
        fun describe():String="Detected original attacks: ${anchors.size} • SFZ triggers: ${hits.size}\n"+
            "Aligned exactly: $lockedCount • unassigned attacks: $missing • unmatched triggers: $extra"+
            (if(excluded>0)" • probable leakage excluded: $excluded" else "")+
            "\nRecovered isolated hits: "+hits.count{it.recovered}+
            (if(residual)" • only safe isolated residual windows are editable." else "")
    }
    fun allAnchorsAudible(anchors:LongArray,measured:LongArray):Boolean{
        if(anchors.isEmpty())return false
        var j=0
        for(target in anchors){
            while(j<measured.size&&measured[j]<target-882L)j++
            if(j>=measured.size||measured[j]>target+882L)return false
            j++
        }
        return true
    }
    fun nearest(sorted:LongArray,frame:Long):Int?{
        if(sorted.isEmpty())return null
        val found=sorted.binarySearch(frame)
        if(found>=0)return found
        val i=-found-1
        return when{ i==0->0;i==sorted.size->i-1;abs(sorted[i-1]-frame)<=abs(sorted[i]-frame)->i-1;else->i }
    }
    fun strength(profile:DrumRhythmAlignment.Profile,index:Int)=profile.strengths.getOrElse(index){0f}
    /** Only reject a very weak coincident candidate dominated by a separated
     * sibling; never reject one with target-class AI evidence. */
    fun filterLeakage(profile:DrumRhythmAlignment.Profile,events:List<DrumMidi.Event>,
                      siblings:List<DrumRhythmAlignment.Profile>):DrumRhythmAlignment.Profile{
        if(siblings.isEmpty()||profile.strengths.size!=profile.onsets.size||profile.onsets.isEmpty())return profile
        val predicted=events.filter{it.on}.map{it.frame}.sorted().toLongArray()
        val median=profile.strengths.sorted()[profile.strengths.size/2]
        val keep=profile.onsets.indices.filter{i->
            val at=profile.onsets[i]
            val supported=nearest(predicted,at)?.let{abs(predicted[it]-at)<=MATCH}==true
            supported||strength(profile,i)>=median*0.25f||siblings.none{s->
                nearest(s.onsets,at)?.let{j->abs(s.onsets[j]-at)<=882L && strength(s,j)>strength(profile,i)*5f}==true
            }
        }
        return if(keep.size==profile.onsets.size)profile else profile.copy(onsets=keep.map{profile.onsets[it]}.toLongArray(),
            tempos=emptyList(),strengths=keep.map{strength(profile,it)}.toFloatArray())
    }
    fun prepare(profile:DrumRhythmAlignment.Profile,events:List<DrumMidi.Event>,id:String,
                excluded:Int=0,residual:DrumResidualReplacement.Plan?=null):Plan{
        val allowed=DrumStemPolicy.notes(id)
        require(events.filter{it.on}.all{it.note in allowed})
        if(residual!=null){
            // Keep the existing fixed safe windows. Only their hit triggers
            // are edited; all audio outside the windows is copied unchanged.
            val hits=residual.windows.mapIndexed{i,w->
                val at=nearest(profile.onsets,w.hit.frame)?.let{profile.onsets[it]}
                    ?.takeIf{it in w.start+441L until w.end-441L}?:w.hit.frame
                Hit(i,w.hit.frame,w.hit.note,w.hit.velocity,at)
            }
            return Plan(profile.frames,hits.map{requireNotNull(it.original)}.toLongArray(),hits,true,
                residual.windows.mapIndexed{i,w->i to (w.start+441L..w.end-441L-1)}.toMap(),excluded)
        }
        val anchors=profile.onsets
        val hits=ArrayList<Hit>()
        val used=HashSet<Pair<Int,Int>>()
        for(e in events.filter{it.on}.sortedBy{it.frame}){
            val idx=nearest(anchors,e.frame)?.takeIf{abs(anchors[it]-e.frame)<=MATCH}
            // Same-class duplicate at one measured attack is not a second hit.
            if(idx!=null&&!used.add(idx to e.note))continue
            hits.add(Hit(hits.size,e.frame,e.note,e.velocity,idx?.let{anchors[it]}))
        }
        // The selected isolated stem has a known drum class. Recover missed
        // independently detected attacks, with estimated rather than invented
        // exact velocity. Never guess a class for whole drums or multi-voice cymbals.
        if(allowed.size==1&&id!="drums_residual"&&profile.strengths.size==anchors.size&&anchors.isNotEmpty()){
            val note=allowed.single()
            val peak=profile.strengths.sorted()[(profile.strengths.lastIndex*0.90).toInt()].coerceAtLeast(1e-8f)
            val typical=hits.map{it.velocity}.sorted().let{if(it.isEmpty())90 else it[it.size/2]}
            for(i in anchors.indices)if((i to note) !in used){
                val velocity=(typical*sqrt((strength(profile,i)/peak).coerceIn(0.01f,1.8f))).roundToInt().coerceIn(1,127)
                hits.add(Hit(hits.size,anchors[i],note,velocity,anchors[i],true))
            }
        }
        require(hits.isNotEmpty()&&hits.size<=250000){"No usable drum hits"}
        return Plan(profile.frames,anchors,hits.sortedWith(compareBy<Hit>{it.frame}.thenBy{it.id}),excluded=excluded)
    }
}
