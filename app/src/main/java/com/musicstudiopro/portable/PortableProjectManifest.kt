package com.musicstudiopro.portable

import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** Common v1 manifest. Device-local paths and tokens are not part of the format. */
class PortableProjectManifest private constructor(
    val projectId:String,val revisionId:String,val assets:Map<String,Long>,val json:String
) {
    companion object {
        private fun obj(v:Any?,keys:Set<String>?=null):JSONObject {
            require(v is JSONObject) {"Expected object"}
            require(keys==null || v.keys().asSequence().toSet()==keys) {"Unexpected or missing fields"}
            return v
        }
        private fun list(v:Any?,max:Int=4096):List<Any> {
            require(v is JSONArray && v.length()<=max) {"Invalid array"}
            return (0 until v.length()).map{v.get(it)}
        }
        private fun text(v:Any?,max:Int=512,empty:Boolean=false):String {
            require(v is String && v.toByteArray(Charsets.UTF_8).size<=max && (empty || v.isNotEmpty()) && v.none{it.code<32 || it.code==127}) {"Invalid text"}
            return v
        }
        private fun match(v:Any?,pattern:String):String = text(v).also{require(it.matches(Regex(pattern))){"Invalid identifier"}}
        private fun uuid(v:Any?)=match(v,"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private fun hash(v:Any?)=match(v,"[0-9a-f]{64}")
        private fun track(v:Any?)=match(v,"[a-z0-9][a-z0-9_-]{0,79}")
        private fun number(v:Any?,lo:Double,hi:Double):Double {
            require(v is Number && v.toDouble().isFinite() && v.toDouble() in lo..hi){"Invalid number"}
            return v.toDouble()
        }
        private fun integer(v:Any?,lo:Long,hi:Long):Long {
            val n=number(v,lo.toDouble(),hi.toDouble());require(n%1.0==0.0){"Invalid integer"};return n.toLong()
        }
        private fun bool(v:Any?):Boolean {require(v is Boolean){"Expected boolean"};return v}
        private fun nil(v:Any?)=v===JSONObject.NULL
        private fun strings(v:Any?,max:Int=256)=list(v,max).map{ text(it) }.also{require(it.size==it.toSet().size){"Duplicate entries"}}
        private val baseNames=setOf("bass","drums","other","vocals","guitar","piano")
        private val targets="accordion acoustic-guitar back-vocal banjo bass bassoon bells bowed_strings brass cello clarinet congas digital-piano dobro double-bass drums electric-guitar flute french-horn glockenspiel guitar harmonica harp harpsichord hh keys kick lead-vocal mandolin marimba oboe organ percussion piano saxophone sitar snare strings synth tambourine timpani toms triangle trombone trumpet tuba ukulele viola violin vocal wind wind-chimes woodwind".split(" ").toSet()
        private val drums=setOf("kick","snare","toms","hh","hi-hat","hihat","cymbals","ride","crash")
        private fun parent(n:String):String=when {
            n in baseNames->n
            n.endsWith("_residual")->n.dropLast(9)
            n=="drums_refined" || n in drums->"drums"
            n in setOf("guitar_refined","acoustic-guitar","electric-guitar")->"guitar"
            n in setOf("vocal","vocals_refined","back-vocal","lead-vocal")->"vocals"
            n=="bass_refined"->"bass"
            n in setOf("piano_refined","digital-piano")->"piano"
            else->"other"
        }
        @JvmStatic fun decode(data:ByteArray):PortableProjectManifest{
            require(data.size<=4*1024*1024){"Manifest too large"}
            val p=obj(JSONObject(data.toString(Charsets.UTF_8)),setOf("format","version","projectId","revisionId","parents","modifiedMs","name","source","assets","inspection","hits","selectedInstruments","selectedTargets","useDrums","separation","tracks","pendingMidi","lastPreset","finalMix"))
            require(text(p.get("format"))=="music-studio-project" && integer(p.get("version"),1,1)==1L)
            val id=uuid(p.get("projectId"));val revision=uuid(p.get("revisionId"))
            val parents=list(p.get("parents"),2).map{uuid(it)}
            require(parents.size==parents.toSet().size && revision !in parents)
            integer(p.get("modifiedMs"),0,9007199254740991L);text(p.get("name"),400)
            val a=obj(p.get("assets"));require(a.length()<=4096)
            val assets=a.keys().asSequence().associate{hash(it) to integer(a.get(it),1,9007199254740991L)}
            val used=mutableSetOf<String>()
            fun blob(v:Any?):String=hash(v).also{require(it in assets){"Missing asset"};used.add(it)}
            val source=obj(p.get("source"),setOf("blob","name"));blob(source.get("blob"))
            val sourceName=text(source.get("name"));require('/' !in sourceName && '\\' !in sourceName && sourceName !in setOf(".",".."))
            val inspection=obj(p.get("inspection"),setOf("bpm","key","estimatedBpm","estimatedKey","report"))
            number(inspection.get("bpm"),20.0,300.0);text(inspection.get("key"),128,true)
            if(!nil(inspection.get("estimatedBpm")))number(inspection.get("estimatedBpm"),20.0,300.0)
            if(!nil(inspection.get("estimatedKey")))text(inspection.get("estimatedKey"),128,true)
            text(inspection.get("report"),4096,true)
            fun hits(v:Any?) {
                for(item in list(v,128)){val h=obj(item,setOf("model","label","score"));text(h.get("model"),128);text(h.get("label"),256);number(h.get("score"),0.0,1.0)}
            }
            hits(p.get("hits"));strings(p.get("selectedInstruments"))
            require(targets.containsAll(strings(p.get("selectedTargets"),53)));bool(p.get("useDrums"))
            fun map(v:Any?):Map<String,String>{val o=obj(v);require(o.length()<=128);return o.keys().asSequence().associate{track(it) to blob(o.get(it))}}
            var active=emptyMap<String,String>();var frames=0L
            if(!nil(p.get("separation"))){
                val sep=obj(p.get("separation"),setOf("frames","base","active"))
                frames=integer(sep.get("frames"),1,1073741812)
                val base=map(sep.get("base"));active=map(sep.get("active"))
                require(base.keys==baseNames && active.isNotEmpty())
                val names=targets+drums+baseNames+setOf("bass_refined","drums_refined","guitar_refined","piano_refined","vocals_refined")+baseNames.map{it+"_residual"}
                require(names.containsAll(active.keys))
                for(n in baseNames){
                    val children=active.keys.filter{it!=n && parent(it)==n && !it.endsWith("_residual")}
                    if(children.isEmpty())require(active[n]==base[n] && n+"_residual" !in active)
                    else require(n !in active && n+"_residual" in active)
                }
            }
            fun preset(v:Any?):String{
                val r=obj(v,setOf("font","name","bank","program"));val font=hash(r.get("font"));if(font in assets)used.add(font)
                text(r.get("name"),256,true);val bank=integer(r.get("bank"),0,16383);val program=integer(r.get("program"),0,127)
                require(bank!=128L);return "$font:$bank:$program"
            }
            if(!nil(p.get("lastPreset")))preset(p.get("lastPreset"))
            val tracks=obj(p.get("tracks"));require(tracks.keys().asSequence().toSet()==active.keys)
            var ready=true;val inputs=mutableMapOf<String,String>()
            for(name in active.keys){
                val t=obj(tracks.get(name),setOf("source","midi","hits","replacement","history","originalGroup","midiSelected","midiGroup","groupChoice","included"))
                val sourceHash=blob(t.get("source"));require(active[name]==sourceHash)
                val hasMIDI=!nil(t.get("midi"))
                if(hasMIDI){
                    val m=obj(t.get("midi"),setOf("blob","bpm","key","noteCount"));blob(m.get("blob"));number(m.get("bpm"),20.0,300.0);text(m.get("key"),128,true)
                    if(!nil(m.get("noteCount")))integer(m.get("noteCount"),0,Int.MAX_VALUE.toLong())
                }
                hits(t.get("hits"))
                val r=obj(t.get("replacement"),setOf("state","preset","audio","requiresRender"))
                val state=text(r.get("state"));val needs=bool(r.get("requiresRender"))
                require(state in setOf("original","draft","confirmed"))
                var audio=sourceHash
                if(state=="original")require(nil(r.get("preset")) && nil(r.get("audio")) && !needs)
                else{
                    require(hasMIDI);preset(r.get("preset"))
                    if(!nil(r.get("audio")))audio=blob(r.get("audio"))
                    require(needs || !nil(r.get("audio")))
                    if(state=="draft" || needs)ready=false
                }
                val h=obj(t.get("history"),setOf("ranked","tried"));val ranked=list(h.get("ranked"),24).map{preset(it)}
                val tried=strings(h.get("tried"),24);require(ranked.size==ranked.toSet().size && ranked.containsAll(tried) && (hasMIDI || ranked.isEmpty()))
                bool(t.get("originalGroup"));bool(t.get("midiSelected"))
                val grouped=bool(t.get("midiGroup"));val choice=text(t.get("groupChoice"))
                require(!grouped || hasMIDI)
                require(choice=="original" || choice=="preview" && state=="draft" || choice=="confirmed" && state=="confirmed")
                if(bool(t.get("included")))inputs[name]=audio
            }
            if(!nil(p.get("pendingMidi"))){
                val batch=obj(p.get("pendingMidi"),setOf("id","targets","bpm","key","initialMidi","checkpoints"))
                uuid(batch.get("id"));number(batch.get("bpm"),20.0,300.0);text(batch.get("key"),128,true)
                val selected=map(batch.get("targets"));require(selected.isNotEmpty() && selected.all{active[it.key]==it.value})
                require(selected.keys.containsAll(map(batch.get("initialMidi")).keys))
                for(item in list(batch.get("checkpoints"),4096)){
                    val c=obj(item,setOf("track","source","blob","model","algorithm","format"));val name=track(c.get("track"))
                    require(selected[name]==hash(c.get("source")));blob(c.get("blob"));hash(c.get("model"));hash(c.get("algorithm"));match(c.get("format"),"[a-z0-9][a-z0-9_-]{0,79}")
                }
            }
            if(!nil(p.get("finalMix"))){
                val mix=obj(p.get("finalMix"),setOf("blob","frames","inputs"));val count=integer(mix.get("frames"),1,1073741812)
                require(ready && inputs.isNotEmpty() && count==frames && map(mix.get("inputs"))==inputs){"Stale or unapproved mix"};blob(mix.get("blob"))
            }
            require(used==assets.keys){"Unreferenced assets"}
            return PortableProjectManifest(id,revision,assets.toMap(),p.toString())
        }
        @JvmStatic fun assetRelativePath(digest:String)="blobs/"+hash(digest)
    }
    fun verifyAssets(directory:File,cancelled:()->Boolean={false}){
        val root=directory.canonicalFile
        for((digest,bytes) in assets.toSortedMap()){
            if(cancelled())throw CancellationException()
            val file=File(root,assetRelativePath(digest))
            require(file.canonicalFile==file.absoluteFile && file.isFile && file.length()==bytes){"Asset path or length mismatch"}
            val md=MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use{input->
                val buffer=ByteArray(1024*1024)
                while(true){if(cancelled())throw CancellationException();val n=input.read(buffer);if(n<0)break;md.update(buffer,0,n)}
            }
            val actual=md.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
            require(actual==digest){"Asset SHA-256 mismatch"}
        }
    }
}
