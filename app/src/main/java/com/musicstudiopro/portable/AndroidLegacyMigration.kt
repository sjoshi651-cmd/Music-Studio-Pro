package com.musicstudiopro.portable

import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException

/** Write a new, independently verified snapshot, never mutate the old project. */
class PortableBlobStaging(private val directory:File,private val cancelled:()->Boolean={false}) {
    val assets=JSONObject()
    private val blobs=File(directory,"blobs")
    init {require(directory.isDirectory && directory.canonicalFile==directory.absoluteFile);require(blobs.mkdir())}
    fun add(source:File):String {
        require(source.isFile && source.canonicalFile==source.absoluteFile && source.length()>0){"Invalid asset source"}
        val length=source.length();val modified=source.lastModified()
        val temp=File.createTempFile("copy-",".part",blobs)
        try{
            val hash=MessageDigest.getInstance("SHA-256")
            var total=0L
            source.inputStream().buffered().use{input->java.io.FileOutputStream(temp).use{out->
                val buffer=ByteArray(1024*1024)
                while(true){
                    if(cancelled())throw CancellationException()
                    val n=input.read(buffer);if(n<0)break
                    total+=n;require(total<=length && blobs.usableSpace>=n.toLong()){"Asset changed or storage full"}
                    hash.update(buffer,0,n);out.write(buffer,0,n)
                }
                out.fd.sync()
            }}
            require(total==length && source.length()==length && source.lastModified()==modified){"Asset changed during migration"}
            val digest=hash.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
            val dest=File(blobs,digest)
            if(dest.exists())require(dest.isFile && dest.length()==length) else check(temp.renameTo(dest))
            assets.put(digest,length)
            return digest
        }finally{temp.delete()}
    }
    fun publish(manifest:JSONObject):PortableProjectManifest {
        manifest.put("assets",assets)
        val result=PortableProjectManifest.decode(manifest.toString().toByteArray(Charsets.UTF_8))
        result.verifyAssets(directory,cancelled)
        if(cancelled())throw CancellationException()
        val file=File(directory,"manifest.json")
        require(!file.exists())
        java.io.FileOutputStream(file).use{it.write(result.json.toByteArray(Charsets.UTF_8));it.fd.sync()}
        return result
    }
}
internal object AndroidLegacyMigration {
    /** resolveFiles and resolveFont are the app's existing path/integrity and library validators. */
    fun snapshot(id:String, audio:File,state:JSONObject,directory:File,
        resolveFiles:(JSONArray,String)->Map<String,File>,resolveFont:(String)->File,resolveTarget:(String)->String,
        cancelled:()->Boolean={false}):PortableProjectManifest {
        val staging=PortableBlobStaging(directory,cancelled)
        fun arr(v:Collection<String>)=JSONArray(v.sorted())
        fun strings(v:JSONArray?)=v?.let{(0 until it.length()).map{i->it.getString(i)}.toSet()}.orEmpty()
        fun map(files:Map<String,File>)=JSONObject().apply{for((k,v) in files.toSortedMap())put(k,staging.add(v))}
        val nullValue=JSONObject.NULL
        val fontCache=mutableMapOf<String,String>()
        fun preset(v:JSONObject):JSONObject {
            val font=v.getString("font")
            val digest=fontCache.getOrPut(font){staging.add(resolveFont(font))}
            return JSONObject().put("font",digest).put("name","").put("bank",v.getInt("bank")).put("program",v.getInt("program"))
        }
        val bpm=state.optDouble("bpm",120.0).takeIf{it.isFinite() && it in 20.0..300.0}?:120.0
        val key=state.optString("key")
        val output=state.optJSONObject("output")
        val base=output?.let{resolveFiles(it.getJSONArray("base"),"stems")}.orEmpty()
        val active=output?.let{resolveFiles(it.getJSONArray("active"),"stems")}.orEmpty()
        val midi=resolveFiles(state.getJSONArray("midi"),"midi")
        require(midi.keys.all{it in active})
        val activeHashes=map(active)
        val separation=output?.let{JSONObject().put("frames",it.getLong("frames")).put("base",map(base)).put("active",activeHashes)}
        val choiceArray=state.getJSONArray("choices")
        val choices=(0 until choiceArray.length()).map{choiceArray.getJSONObject(it)}.associateBy{it.getString("id")}
        require(choices.size==choiceArray.length() && choices.keys.all{it in midi})
        val included=strings(state.optJSONArray("included"));val originalGroup=strings(state.optJSONArray("playbackSelection"))
        val selected=strings(state.optJSONArray("midiSelection"));val group=strings(state.optJSONArray("midiGroup"))
        val tracks=JSONObject()
        val midiHashes=map(midi)
        for(name in active.keys.sorted()){
            val choice=choices[name]
            val replacement=if(choice==null) JSONObject().put("state","original").put("preset",nullValue).put("audio",nullValue).put("requiresRender",false)
            else JSONObject().put("state",if(choice.optBoolean("confirmed"))"confirmed" else "draft").put("preset",preset(choice)).put("audio",nullValue).put("requiresRender",true)
            val history=state.optJSONObject("bestHistory")?.optJSONObject(name)
            val ranked=JSONArray();val tried=JSONArray()
            history?.let{h->
                val r=h.getJSONArray("ranked");for(i in 0 until r.length())ranked.put(preset(r.getJSONObject(i)))
                val t=h.getJSONArray("tried");for(i in 0 until t.length()){
                    val p=preset(t.getJSONObject(i));tried.put(p.getString("font")+":"+p.getInt("bank")+":"+p.getInt("program"))
                }
            }
            tracks.put(name,JSONObject().put("source",activeHashes.getString(name))
                .put("midi",if(name in midi)JSONObject().put("blob",midiHashes.getString(name)).put("bpm",bpm).put("key",key).put("noteCount",nullValue) else nullValue)
                .put("hits",JSONArray()).put("replacement",replacement).put("history",JSONObject().put("ranked",ranked).put("tried",tried))
                .put("originalGroup",name in originalGroup).put("midiSelected",name in selected).put("midiGroup",name in group && name in midi)
                .put("groupChoice","original").put("included",name in included))
        }
        val pending=state.optString("pending").takeIf{it.isNotBlank()}?.let{raw->
            val p=JSONObject(raw)
            require(resolveFiles(p.getJSONArray("originals"),"stems")==active){"Stale paused MIDI batch"}
            val targets=resolveFiles(p.getJSONArray("stems"),"stems")
            require(targets.all{active[it.key]==it.value})
            JSONObject().put("id",UUID.nameUUIDFromBytes((id+":"+raw).toByteArray(Charsets.UTF_8)).toString())
                .put("targets",map(targets)).put("bpm",p.getDouble("bpm")).put("key",p.optString("key"))
                .put("initialMidi",JSONObject()).put("checkpoints",JSONArray())
        }
        val originalName=state.optString("sourceName","source.audio").takeIf{it.isNotBlank() && '/' !in it && '\\' !in it}?: "source.audio"
        val manifest=JSONObject().put("format","music-studio-project").put("version",1)
            .put("projectId",id.lowercase(java.util.Locale.ROOT)).put("revisionId",UUID.randomUUID().toString()).put("parents",JSONArray())
            .put("modifiedMs",state.getLong("modified")).put("name",state.getString("name"))
            .put("source",JSONObject().put("blob",staging.add(audio)).put("name",originalName))
            .put("inspection",JSONObject().put("bpm",bpm).put("key",key).put("estimatedBpm",if(state.isNull("bpm"))nullValue else bpm)
                .put("estimatedKey",if(key.isBlank())nullValue else key).put("report",MixVolumeState.withReport(state.optString("inspection"),MixVolumeState.decode(state.optJSONObject("mixVolumes"),MixVolumeState.allowed(active.keys,"drums" in base)),MixVolumeState.allowed(active.keys,"drums" in base))))
            .put("hits",state.getJSONArray("hits")).put("selectedInstruments",arr(strings(state.optJSONArray("instruments"))))
            .put("selectedTargets",arr(strings(state.optJSONArray("models")).map(resolveTarget).toSet())).put("useDrums",state.optBoolean("useDrum"))
            .put("separation",separation?:nullValue).put("tracks",tracks).put("pendingMidi",pending?:nullValue)
            .put("lastPreset",state.optJSONObject("lastPreset")?.let{preset(it)}?:nullValue).put("finalMix",nullValue)
        return staging.publish(manifest)
    }
}
