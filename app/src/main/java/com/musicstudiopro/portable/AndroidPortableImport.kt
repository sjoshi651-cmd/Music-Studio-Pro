package com.musicstudiopro.portable

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.json.JSONObject
import org.json.JSONArray

/** Convert verified portable metadata to Android local metadata. All paths are freshly
 * assigned by the caller; the portable manifest never supplies local paths. */
internal object AndroidPortableImport {
    fun materialize(snapshot:File,project:File,stemFolder:File,midiFolder:File,
        encode:(Map<String,File>)->JSONArray,
        validateStems:(Long,Map<String,File>,Map<String,File>,Map<String,File>,Map<String,File>)->Unit,
        validateMIDI:(File)->Boolean,resolveFont:(String,File?,Int,Int)->File,resolveTarget:(String)->String,
        cancelled:()->Boolean={false}):JSONObject{
        val manifestFile=File(snapshot,"manifest.json")
        require(manifestFile.length() in 1L..4194304L){"Missing or invalid project manifest"}
        val manifest=PortableProjectManifest.decode(manifestFile.readBytes())
        manifest.verifyAssets(snapshot,cancelled)
        val p=JSONObject(manifest.json)
        fun blob(hash:String)=File(snapshot,PortableProjectManifest.assetRelativePath(hash)).also{require(hash in manifest.assets)}
        fun copy(hash:String,dest:File):File{
            require(!dest.exists() && dest.parentFile.isDirectory){"Cannot create local project asset"}
            val size=manifest.assets.getValue(hash)
            val md=MessageDigest.getInstance("SHA-256")
            var total=0L
            blob(hash).inputStream().buffered().use{input->FileOutputStream(dest).use{out->
                val buf=ByteArray(1024*1024)
                while(true){
                    if(cancelled())throw CancellationException()
                    val n=input.read(buf);if(n<0)break
                    total+=n;require(total<=size){"Project asset size changed"}
                    require(dest.parentFile.usableSpace>=n.toLong()){"Not enough free device storage to import this project"}
                    md.update(buf,0,n);out.write(buf,0,n)
                }
                out.fd.sync()
            }}
            require(total==size && md.digest().joinToString(""){"%02x".format(it.toInt() and 255)}==hash){"Local project asset checksum or size mismatch"}
            return dest.canonicalFile
        }
        fun array(v:Collection<String>)=JSONArray(v.sorted())
        fun hashes(o:JSONObject)=o.keys().asSequence().associateWith{o.getString(it)}
        val audio=copy(p.getJSONObject("source").getString("blob"),File(project,"source.audio"))
        val sep=p.optJSONObject("separation")
        val base=linkedMapOf<String,File>();val active=linkedMapOf<String,File>();val other=linkedMapOf<String,File>();val drums=linkedMapOf<String,File>()
        if(sep!=null){
            val b=hashes(sep.getJSONObject("base"));val ac=hashes(sep.getJSONObject("active"))
            for((name,hash) in b)base[name]=copy(hash,File(stemFolder,"base-$name.wav"))
            for((name,hash) in ac){
                val same=b[name]==hash
                active[name]=if(same)base.getValue(name) else copy(hash,File(stemFolder,"active-$name.wav"))
                if(!same && name!="drums_residual" && name!="other_residual"){
                    if(name in setOf("kick","snare","toms","hh","hihat","hi-hat","cymbals","ride","crash"))drums[name]=active.getValue(name)
                    else other[name]=active.getValue(name)
                }
            }
            // Reject Mac-only direct refinements instead of flattening or losing tracks.
            validateStems(sep.getLong("frames"),base,other,drums,active)
        }
        val inspection=p.getJSONObject("inspection")
        val mixerNote=MixVolumeState.readReport(inspection.getString("report"),MixVolumeState.allowed(active.keys,"drums" in base))
        val tracks=p.getJSONObject("tracks")
        val midi=linkedMapOf<String,File>();val choices=JSONArray();val histories=JSONObject()
        val originalGroup=mutableSetOf<String>();val selected=mutableSetOf<String>();val midiGroup=mutableSetOf<String>();val included=mutableSetOf<String>()
        fun preset(v:JSONObject):JSONObject{
            val hash=v.getString("font");val bank=v.getInt("bank");val program=v.getInt("program")
            val name=v.getString("name").ifBlank{"SoundFont "+hash.take(12)}
            val font=try{resolveFont(hash,if(hash in manifest.assets)blob(hash) else null,bank,program)}
            catch(e:CancellationException){throw e}
            catch(e:Exception){
                throw IllegalArgumentException("Required SoundFont/preset: $name (bank $bank, program $program, SHA-256 $hash). "+(e.message ?: "Not available or invalid"),e)
            }
            return JSONObject().put("font",font.canonicalPath).put("bank",bank).put("program",program)
        }
        for(name in active.keys.sorted()){
            val t=tracks.getJSONObject(name)
            t.optJSONObject("midi")?.let{m->
                val f=copy(m.getString("blob"),File(midiFolder,"$name.mid"));require(validateMIDI(f)){"Invalid MIDI"};midi[name]=f
            }
            val r=t.getJSONObject("replacement")
            if(r.getString("state")!="original"){
                // Android's existing restoreChoices verifies a fresh render before approval.
                val c=preset(r.getJSONObject("preset")).put("id",name)
                    .put("confirmed",r.getString("state")=="confirmed" && !r.getBoolean("requiresRender"))
                choices.put(c)
            }
            val h=t.getJSONObject("history")
            val ranked=JSONArray();val tried=JSONArray();val triedIds=h.getJSONArray("tried").let{v->(0 until v.length()).map{v.getString(it)}.toSet()}
            val rs=h.getJSONArray("ranked")
            for(i in 0 until rs.length()){
                val v=rs.getJSONObject(i);val local=preset(v);ranked.put(local)
                if(v.getString("font")+":"+v.getInt("bank")+":"+v.getInt("program") in triedIds)tried.put(local)
            }
            if(ranked.length()>0)histories.put(name,JSONObject().put("ranked",ranked).put("tried",tried))
            if(t.getBoolean("originalGroup"))originalGroup.add(name)
            if(t.getBoolean("midiSelected"))selected.add(name)
            if(t.getBoolean("midiGroup"))midiGroup.add(name)
            if(t.getBoolean("included"))included.add(name)
        }
        val targetArray=p.getJSONArray("selectedTargets")
        val targetIDs=(0 until targetArray.length()).map{resolveTarget(targetArray.getString(it))}
        val pending=p.optJSONObject("pendingMidi")?.let{b->
            // Completed MIDI is retained; only missing conversions are queued on this device.
            val initial=hashes(b.getJSONObject("initialMidi"))
            val targets=hashes(b.getJSONObject("targets")).keys.filter{it !in midi || initial[it]==tracks.getJSONObject(it).optJSONObject("midi")?.optString("blob")}.associateWith{active.getValue(it)}
            if(targets.isEmpty())"" else JSONObject().put("stems",encode(targets)).put("originals",encode(active))
                .put("bpm",b.getDouble("bpm")).put("key",b.getString("key")).put("source","").toString()
        }.orEmpty()
        val state=JSONObject().put("version",1).put("name",p.getString("name")).put("modified",p.getLong("modifiedMs"))
            .put("audioBytes",audio.length()).put("audioModified",audio.lastModified()).put("source","")
            .put("sourceName",p.getJSONObject("source").getString("name")).put("bpm",inspection.get("estimatedBpm"))
            .put("key",inspection.getString("key")).put("inspection",mixerNote.inspection).put("mixVolumes",MixVolumeState.encode(mixerNote.volumes))
            .put("pending",pending).put("hits",p.getJSONArray("hits")).put("instruments",p.getJSONArray("selectedInstruments"))
            .put("midiSelection",array(selected)).put("playbackSelection",array(originalGroup)).put("midiGroup",array(midiGroup))
            .put("models",array(targetIDs)).put("useDrum",p.getBoolean("useDrums")).put("midi",encode(midi))
            .put("session",manifest.revisionId.replace("-","").repeat(2)).put("choices",choices).put("bestHistory",histories)
            .put("lastPreset",p.optJSONObject("lastPreset")?.let{preset(it)}?:JSONObject.NULL)
            .put("mixVisible",sep!=null).put("included",array(included)).put("portableRevision",manifest.revisionId)
        if(sep!=null)state.put("output",JSONObject().put("frames",sep.getLong("frames")).put("base",encode(base)).put("other",encode(other)).put("drums",encode(drums)).put("active",encode(active)))
        // Preserve original archive metadata for later cross-platform fields; never authorize cached mix from it.
        File(project,"portable-import.json").writeText(manifest.json)
        if(cancelled())throw CancellationException()
        return state
    }
}
