package com.musicstudiopro.replacement

import com.musicstudiopro.sfz.DrumHitTiming
import com.musicstudiopro.sfz.DrumStemPolicy
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Immutable full Android session snapshot. Assets are copied into the named
 * project, never owned by the live panel. The manifest is committed last. */
internal object LocalMixSnapshot {
    data class Drum(val source:File,val wav:File,val name:String,val manual:Boolean,val plan:DrumHitTiming.Plan?)
    data class Preview(val instrument:ReplacementSession.Instrument,val wav:File,val name:String)
    data class Approval(val ids:Set<String>,val dry:File,val wet:File)
    data class State(val frames:Long,val whole:Boolean,val group:Set<String>,val included:Set<String>,
        val visible:Boolean,val tracks:List<ReplacementSession.Track>,val drums:Map<String,Drum>,
        val previews:Map<String,Preview>,val finalMix:File?,val approval:Approval?)
    private fun strings(a:JSONArray):Set<String> = (0 until a.length()).map{a.getString(it)}.toSet()
    private fun array(s:Set<String>)=JSONArray(s.sorted())
    private fun id(s:String):String=s.also{require(it.matches(Regex("[a-zA-Z0-9_-]{1,80}")))}
    private fun instrument(x:ReplacementSession.Instrument)=JSONObject().put("font",x.soundFontId).put("bank",x.bank).put("program",x.program)
    private fun instrument(x:JSONObject)=ReplacementSession.Instrument(x.getString("font"),x.getInt("bank"),x.getInt("program"))
    private fun copy(source:File,dest:File,cancelled:()->Boolean):String{
        require(source.isFile&&!dest.exists())
        check(dest.parentFile!!.usableSpace>=source.length()+4L*1024*1024){"Insufficient space to save or restore complete replacement audio"}
        val digest=MessageDigest.getInstance("SHA-256")
        try{
            source.inputStream().buffered().use{input->
                dest.outputStream().buffered().use{out->
                    val b=ByteArray(65536)
                    while(true){if(cancelled())throw CancellationException(); val n=input.read(b);if(n<0)break
                        out.write(b,0,n);digest.update(b,0,n)}
                }
            }
            require(dest.length()==source.length())
            return digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
        }catch(t:Throwable){dest.delete();throw t}
    }
    fun planJson(p:DrumHitTiming.Plan):JSONObject=JSONObject().put("frames",p.frames)
        .put("anchors",JSONArray(p.anchors.toList())).put("residual",p.residual).put("excluded",p.excluded)
        .put("hits",JSONArray().apply{p.hits.forEach{h->put(JSONObject().put("id",h.id).put("frame",h.frame)
            .put("note",h.note).put("velocity",h.velocity).put("original",h.original?:JSONObject.NULL).put("recovered",h.recovered))}})
        .put("limits",JSONArray().apply{p.limits.toSortedMap().forEach{(id,r)->put(JSONObject().put("id",id).put("start",r.first).put("end",r.last))}})
    fun decodePlan(j:JSONObject,stem:String,frames:Long):DrumHitTiming.Plan{
        require(j.getLong("frames")==frames)
        val a=j.getJSONArray("anchors");require(a.length() in 1..250000)
        val anchors=LongArray(a.length()){a.getLong(it)}
        require(anchors.all{it in 0 until frames}&&anchors.indices.drop(1).all{anchors[it]>anchors[it-1]})
        val h=j.getJSONArray("hits");require(h.length() in 1..250000)
        val allowed=DrumStemPolicy.notes(stem)
        val hits=(0 until h.length()).map{i->h.getJSONObject(i).let{v->
            DrumHitTiming.Hit(v.getInt("id"),v.getLong("frame"),v.getInt("note"),v.getInt("velocity"),
                if(v.isNull("original"))null else v.getLong("original"),v.getBoolean("recovered"))
        }}
        require(hits.map{it.id}.toSet().size==hits.size&&hits.all{it.id>=0&&it.frame in 0 until frames&&it.note in allowed&&
            it.velocity in 1..127&&(it.original==null||anchors.binarySearch(it.original)>=0)})
        val l=j.getJSONArray("limits");require(l.length()<=hits.size)
        val limits=(0 until l.length()).associate{i->l.getJSONObject(i).let{it.getInt("id") to (it.getLong("start")..it.getLong("end"))}}
        val residual=j.getBoolean("residual")
        require(residual==(stem=="drums_residual")&&limits.size==l.length())
        require(if(residual)limits.keys==hits.map{it.id}.toSet() else limits.isEmpty())
        val byId=hits.associateBy{it.id}
        require(limits.all{(k,r)->r.first>=0&&r.last<frames&&!r.isEmpty()&&byId.getValue(k).frame in r})
        val excluded=j.getInt("excluded");require(excluded>=0)
        return DrumHitTiming.Plan(frames,anchors,hits,residual,limits,excluded).also{it.events()}
    }
    fun save(project:File,s:State,cancelled:()->Boolean):JSONObject{
        val folder=File(project,"mix-"+UUID.randomUUID());check(folder.mkdir())
        try{
            fun asset(name:String,file:File):JSONObject{
                require(AlignedWav.valid(file,44100,s.frames))
                val dest=File(folder,id(name)+".wav")
                val sha=copy(file,dest,cancelled)
                return JSONObject().put("name",dest.name).put("bytes",dest.length()).put("sha256",sha)
            }
            val drums=JSONObject()
            for((name,d) in s.drums){
                val entry=JSONObject().put("name",d.name).put("manual",d.manual).put("audio",asset("sfz-"+name,d.wav))
                entry.put("sourceSha",FullTrackRenderer.sha256(d.source,cancelled))
                d.plan?.let{entry.put("plan",planJson(it))}
                drums.put(id(name),entry)
            }
            val previews=JSONObject()
            for((name,p) in s.previews)previews.put(id(name),JSONObject().put("instrument",instrument(p.instrument))
                .put("name",p.name).put("audio",asset("sf2-"+name,p.wav)))
            val records=JSONArray()
            for(t in s.tracks){
                require(t.instrument==null||!t.previewed||s.previews[t.id]?.instrument==t.instrument){"Missing verified preview for "+t.id}
                require(t.instrument==null||!t.confirmed||t.previewed)
                records.put(JSONObject().put("id",id(t.id)).put("instrument",t.instrument?.let{instrument(it)}?:JSONObject.NULL)
                    .put("previewed",t.previewed).put("confirmed",t.confirmed))
            }
            val j=JSONObject().put("version",1).put("folder",folder.name).put("frames",s.frames)
                .put("whole",s.whole).put("group",array(s.group)).put("included",array(s.included))
                .put("visible",s.visible).put("tracks",records).put("drums",drums).put("previews",previews)
            s.finalMix?.let{j.put("final",asset("final",it))}
            s.approval?.let{j.put("approval",JSONObject().put("ids",array(it.ids)).put("dry",asset("drum-dry",it.dry)).put("wet",asset("drum-wet",it.wet)))}
            if(cancelled())throw CancellationException()
            return j
        }catch(t:Throwable){folder.deleteRecursively();throw t}
    }
    fun folder(project:File,j:JSONObject):File{
        val name=j.getString("folder");require(name.matches(Regex("mix-[0-9a-f-]{36}")))
        return File(project,name).also{require(it.isDirectory&&it.canonicalFile.parentFile==project.canonicalFile)}
    }
    fun load(project:File,cache:File,j:JSONObject,frames:Long,active:Map<String,File>,whole:File?,
             midi:Set<String>,cancelled:()->Boolean):State{
        require(j.getInt("version")==1&&j.getLong("frames")==frames)
        val saved=folder(project,j)
        val live=File(cache,"restored-mix-"+UUID.randomUUID());check(live.mkdir())
        try{
            fun asset(a:JSONObject,final:Boolean=false):File{
                val name=a.getString("name");require(name.matches(Regex("[a-zA-Z0-9_-]{1,100}\\.wav")))
                val file=File(saved,name);val sha=a.getString("sha256")
                require(sha.matches(Regex("[0-9a-f]{64}"))&&file.canonicalFile.parentFile==saved.canonicalFile&&
                    file.length()==a.getLong("bytes")&&AlignedWav.valid(file,44100,frames)){"Saved replacement audio missing or changed"}
                val tmp=File(live,UUID.randomUUID().toString()+".wav")
                require(copy(file,tmp,cancelled)==sha){"Saved replacement checksum mismatch"}
                if(!final)return tmp
                val root=File(cache,"replacement-full-mixes");check(root.isDirectory||root.mkdirs())
                val key=MessageDigest.getInstance("SHA-256").digest((sha+UUID.randomUUID()).toByteArray()).joinToString(""){"%02x".format(it.toInt() and 255)}
                val dest=File(root,key+".wav");check(tmp.renameTo(dest))
                File(root,dest.name+".sha256").writeText(sha)
                return dest
            }
            val route=com.musicstudiopro.sfz.DrumStemRouting(active,whole?.takeUnless{it==active["drums"]})
            val allowed=active.keys+(if(route.canChooseWhole)setOf("drums")else emptySet())
            val group=strings(j.getJSONArray("group"));val included=strings(j.getJSONArray("included"))
            require(group.all{it in allowed}&&included.all{it in active})
            val wholeMode=j.getBoolean("whole");require(!wholeMode||route.canChooseWhole||!route.split)
            val records=j.getJSONArray("tracks");require(records.length()==active.size)
            val tracks=(0 until records.length()).map{i->records.getJSONObject(i).let{t->
                val k=t.getString("id");val v=t.optJSONObject("instrument")?.let{instrument(it)}
                require(k in active&&(v==null||k in midi))
                ReplacementSession.Track(k,v,previewed=t.getBoolean("previewed"),confirmed=t.getBoolean("confirmed"))
            }}
            require(tracks.map{it.id}.toSet()==active.keys&&tracks.none{it.instrument!=null&&it.confirmed&&!it.previewed})
            val dj=j.getJSONObject("drums")
            val drums=dj.keys().asSequence().associateWith{k->
                val source=route.source(k)?:error("Saved drum source unavailable: "+k)
                val d=dj.getJSONObject(k);require(FullTrackRenderer.sha256(source,cancelled)==d.getString("sourceSha")){"Saved drum source changed"}
                Drum(source,asset(d.getJSONObject("audio")),d.getString("name"),d.getBoolean("manual"),
                    d.optJSONObject("plan")?.let{decodePlan(it,k,frames)})
            }
            val pj=j.getJSONObject("previews")
            val previews=pj.keys().asSequence().associateWith{k->
                val p=pj.getJSONObject(k);val v=instrument(p.getJSONObject("instrument"))
                require(tracks.any{it.id==k&&it.instrument==v&&it.previewed})
                Preview(v,asset(p.getJSONObject("audio")),p.getString("name"))
            }
            require(tracks.all{it.instrument==null||!it.previewed||it.id in previews})
            val mix=j.optJSONObject("final")?.let{asset(it,true)}
            require(mix==null||tracks.filter{it.id in route.visible(wholeMode)}.all{it.confirmed})
            val approval=j.optJSONObject("approval")?.let{p->
                val ids=strings(p.getJSONArray("ids"));require(ids.all{it in route.drumIds(wholeMode)})
                Approval(ids,asset(p.getJSONObject("dry")),asset(p.getJSONObject("wet")))
            }
            return State(frames,wholeMode,group,included,j.getBoolean("visible"),tracks,drums,previews,mix,approval)
        }catch(t:Throwable){live.deleteRecursively();throw t}
    }
}
