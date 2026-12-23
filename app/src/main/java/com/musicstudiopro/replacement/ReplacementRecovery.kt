package com.musicstudiopro.replacement

import android.content.Context
import com.musicstudiopro.MidiWriter
import com.musicstudiopro.portable.MixVolumeState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Last completed MIDI batch, plus draft replacement choices. No playback approvals are restored. */
class ReplacementRecovery(context: Context) {
    private val root = context.filesDir
    private val prefs = context.getSharedPreferences("midi-recovery", Context.MODE_PRIVATE)
    data class Saved(val id: String, val originals: Map<String,File>, val midi: Map<String,File>,
                     val sourceUri: String?, val choices: Map<String,ReplacementSession.Instrument>,
                     val lastPreset: ReplacementSession.Instrument? = null,
                     val bestHistory: Map<String,BestInstrumentHistory> = emptyMap(),val volumes:Map<String,Int> = emptyMap())

    private fun encode(files: Map<String,File>): JSONArray = JSONArray().apply {
        for ((name,file) in files.toSortedMap()) put(JSONObject().put("name",name)
            .put("path",file.canonicalPath).put("bytes",file.length()).put("modified",file.lastModified()))
    }

    private fun decode(array: JSONArray, directory: String): Map<String,File> {
        val base = File(root,directory).canonicalPath + File.separator
        val files = linkedMapOf<String,File>()
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            val name = item.getString("name")
            require(name.matches(Regex("[a-zA-Z0-9_-]+")) && name !in files)
            val file = File(item.getString("path")).canonicalFile
            require(file.path.startsWith(base) && file.isFile &&
                file.length()==item.getLong("bytes") && file.lastModified()==item.getLong("modified")) {
                "Saved file is missing or changed: $name"
            }
            files[name] = file
        }
        return files
    }

    fun complete(id: String, originals: Map<String,File>, midi: Map<String,File>, sourceUri: String?, tracks: List<ReplacementSession.Track> = emptyList(), lastPreset: ReplacementSession.Instrument? = null, bestHistory: Map<String,BestInstrumentHistory> = emptyMap(),volumes:Map<String,Int> = emptyMap()) {
        require(id.matches(Regex("[0-9a-f]{64}")))
        require(originals.isNotEmpty() && midi.isNotEmpty() && midi.keys.all { it in originals })
        val obj = JSONObject().put("version",1).put("id",id)
            .put("originals",encode(originals)).put("midi",encode(midi))
            .put("source",sourceUri.orEmpty()).put("choices",JSONArray().apply {
                for (track in tracks) track.instrument?.takeIf { track.id in midi }?.let { instrument ->
                    put(JSONObject().put("track",track.id).put("font",instrument.soundFontId).put("bank",instrument.bank).put("program",instrument.program))
                }
            })
        obj.put("lastPreset",PresetMemory.encode(lastPreset) ?: JSONObject.NULL)
            .put("bestHistory",BestInstrumentHistory.encode(bestHistory.filterKeys { it in midi }))
            .put("mixVolumes",MixVolumeState.encode(MixVolumeState.decode(MixVolumeState.encode(volumes),MixVolumeState.allowed(originals.keys,"drums_residual" in originals))))
        check(prefs.edit().putString("completed-replacement",obj.toString()).remove("pending").commit()) {
            "Could not save completed replacement session"
        }
    }

    /** Synchronize recovery without deleting files or named project snapshots. */
    fun updateAfterRefinement(id:String?, originals:Map<String,File>, midi:Map<String,File>,
        sourceUri:String?, tracks:List<ReplacementSession.Track>, lastPreset:ReplacementSession.Instrument?,
        bestHistory:Map<String,BestInstrumentHistory>,volumes:Map<String,Int> = emptyMap()) {
        require(!prefs.contains("pending")) { "Resume pending MIDI first" }
        require(midi.keys.all{it in originals})
        if(midi.isNotEmpty()){
            requireNotNull(id)
            complete(id,originals,midi,sourceUri,tracks,lastPreset,bestHistory,volumes)
        }else{
            val raw=prefs.getString("completed-replacement",null) ?: return
            val saved=JSONObject(raw)
            if((id!=null && saved.optString("id")==id) ||
                (sourceUri!=null && saved.optString("source")==sourceUri)){
                check(prefs.edit().remove("completed-replacement").commit()){"Could not clear stale MIDI recovery"}
            }
        }
    }
    fun load(): Saved {
        val obj = JSONObject(prefs.getString("completed-replacement",null)
            ?: error("No saved completed MIDI session"))
        require(obj.getInt("version")==1)
        val id = obj.getString("id")
        require(id.matches(Regex("[0-9a-f]{64}")))
        val originals = decode(obj.getJSONArray("originals"),"stems")
        val midi = decode(obj.getJSONArray("midi"),"midi")
        require(originals.isNotEmpty() && midi.isNotEmpty() && midi.keys.all { it in originals })
        val frames = AlignedWav.frames(originals.values.first())
        require(originals.values.all { AlignedWav.valid(it,44100,frames) })
        require(midi.values.all { MidiWriter.isComplete(it) })
        val choices = linkedMapOf<String,ReplacementSession.Instrument>()
        val arr = obj.getJSONArray("choices")
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val track = item.getString("track")
            require(track in midi && track !in choices)
            choices[track] = ReplacementSession.Instrument(item.getString("font"),
                item.getInt("bank"),item.getInt("program"))
        }
        return Saved(id, originals, midi, obj.optString("source").takeIf { it.isNotBlank() },choices,PresetMemory.decode(obj.optJSONObject("lastPreset")),BestInstrumentHistory.decode(obj.optJSONObject("bestHistory"),midi.keys),
            MixVolumeState.decode(obj.optJSONObject("mixVolumes"),MixVolumeState.allowed(originals.keys,"drums_residual" in originals)))
    }

    fun saveVolumes(id:String,volumes:Map<String,Int>){
        val raw=prefs.getString("completed-replacement",null)?:return
        val obj=JSONObject(raw)
        if(obj.getString("id")!=id)return
        val names=obj.getJSONArray("originals").let{a->(0 until a.length()).map{a.getJSONObject(it).getString("name")}.toSet()}
        val verified=MixVolumeState.decode(MixVolumeState.encode(volumes),MixVolumeState.allowed(names,"drums_residual" in names))
        obj.put("mixVolumes",MixVolumeState.encode(verified))
        check(prefs.edit().putString("completed-replacement",obj.toString()).commit()){"Could not save mixer volumes"}
    }

    fun saveChoices(id: String, tracks: List<ReplacementSession.Track>, lastPreset: ReplacementSession.Instrument? = null, bestHistory: Map<String,BestInstrumentHistory> = emptyMap()) {
        val raw = prefs.getString("completed-replacement",null) ?: return
        val obj = JSONObject(raw)
        if (obj.getString("id") != id) return
        val choices = JSONArray()
        for (track in tracks) track.instrument?.let { instrument ->
            choices.put(JSONObject().put("track",track.id).put("font",instrument.soundFontId)
                .put("bank",instrument.bank).put("program",instrument.program))
        }
        obj.put("choices",choices).put("lastPreset",PresetMemory.encode(lastPreset) ?: JSONObject.NULL)
            .put("bestHistory",BestInstrumentHistory.encode(bestHistory))
        check(prefs.edit().putString("completed-replacement",obj.toString()).commit()) {
            "Could not save replacement choices"
        }
    }
}
