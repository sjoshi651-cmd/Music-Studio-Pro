package com.musicstudiopro

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Named offline snapshots. Audio is copied; immutable stems and MIDI are referenced. */
internal class ProjectStore(private val context: Context) {
    private val root = File(context.filesDir,"projects")
    data class Entry(val id:String,val name:String,val modified:Long)
    data class Loaded(val id:String,val audio:File,val state:JSONObject)
    private fun directory(id:String):File {
        require(id.matches(Regex("[0-9a-f-]{36}")))
        val dir=File(root,id)
        require(dir.canonicalFile.parentFile==root.canonicalFile && dir.canonicalFile.name==id)
        return dir
    }
    private fun manifest(dir:File)=AtomicFile(File(dir,"project.json"))
    fun list():List<Entry> = root.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { dir ->
        runCatching {
            val state=JSONObject(manifest(directory(dir.name)).readFully().toString(Charsets.UTF_8))
            require(state.getInt("version")==1)
            Entry(dir.name,state.getString("name"),state.getLong("modified"))
        }.getOrNull()
    }.sortedByDescending { it.modified }

    fun hasSavedPending(raw:String):Boolean {
        fun identity(value:String):String = JSONObject(value).apply { remove("source") }.toString()
        return list().any { entry -> runCatching {
            val pending=load(entry.id).state.optString("pending")
            pending.isNotBlank() && identity(pending)==identity(raw)
        }.getOrDefault(false) }
    }

    fun save(existing:String?,name:String,source:Uri,state:JSONObject,cancelled:()->Boolean):Loaded {
        require(name.trim().length in 1..100) { "Enter a project name (1–100 characters)" }
        val id=existing ?: UUID.randomUUID().toString()
        val dir=directory(id)
        val fresh=existing==null
        if(fresh) check(dir.mkdirs()) { "Cannot create project" } else check(dir.isDirectory)
        val audio=File(dir,"source.audio")
        try {
            if(fresh) {
                val input=context.contentResolver.openInputStream(source) ?: error("Cannot open original audio")
                input.use { stream ->
                    audio.outputStream().buffered().use { out ->
                        val buffer=ByteArray(65536);var total=0L
                        while(true) {
                            if(cancelled()) throw java.util.concurrent.CancellationException()
                            val n=stream.read(buffer)
                            if(n<0) break
                            check(dir.usableSpace>=n.toLong()) { "Insufficient project storage" }
                            out.write(buffer,0,n);total+=n
                            ProcessingProgress.report("Saving original audio",total,0L)
                        }
                    }
                }
            } else load(id)
            require(audio.isFile && audio.length()>0) { "Project source missing or empty" }
            if(cancelled()) throw java.util.concurrent.CancellationException()
            state.put("version",1).put("name",name.trim()).put("modified",System.currentTimeMillis())
                .put("audioBytes",audio.length()).put("audioModified",audio.lastModified())
            val file=manifest(dir)
            val out=file.startWrite()
            try {
                out.write(state.toString().toByteArray(Charsets.UTF_8));file.finishWrite(out)
            } catch(t:Throwable) { file.failWrite(out);throw t }
            return Loaded(id,audio,state)
        } catch(t:Throwable) {
            if(fresh) dir.deleteRecursively()
            throw t
        }
    }

    fun load(id:String):Loaded {
        val dir=directory(id)
        val state=JSONObject(manifest(dir).readFully().toString(Charsets.UTF_8))
        val audio=File(dir,"source.audio")
        require(state.getInt("version")==1 && audio.canonicalFile.parentFile==dir.canonicalFile &&
            audio.isFile && audio.length()==state.getLong("audioBytes") &&
            audio.lastModified()==state.getLong("audioModified")) { "Saved project audio is missing or changed" }
        return Loaded(id,audio,state)
    }

    /** Phase 2: stage a portable copy of a saved project, leaving the original untouched. */
    fun stagePortable(id:String,destination:File,cancelled:()->Boolean={false}):com.musicstudiopro.portable.PortableProjectManifest {
        val saved=load(id)
        val state=saved.state
        val output=state.optJSONObject("output")?.let { o ->
            RoformerOnlyPipeline.Output(o.getLong("frames"),decode(o.getJSONArray("base"),"stems"),
                decode(o.getJSONArray("other"),"stems"),decode(o.getJSONArray("drums"),"stems"),decode(o.getJSONArray("active"),"stems"))
                .also { require(it.valid()) {"Invalid legacy stems"} }
        }
        require(decode(state.getJSONArray("midi"),"midi").all{it.key in output?.active.orEmpty() && MidiWriter.isComplete(it.value)})
        require(!destination.exists() && destination.mkdir()) {"Choose a new staging directory"}
        try {
            val synthesis=com.musicstudiopro.replacement.InstrumentSynthesis(context)
            val fonts by lazy { synthesis.soundFonts(cancelled).associateBy{it.canonicalPath} }
            val catalog by lazy { DriveRoformerDownloads.parseCatalog(context.assets.open("private-model-catalog.json").bufferedReader().use{it.readText()}).associate{it.sha to it.target} }
            return com.musicstudiopro.portable.AndroidLegacyMigration.snapshot(id,saved.audio.canonicalFile,state,destination.canonicalFile,
                { rows,folder -> decode(rows,folder) },
                { path -> fonts[File(path).canonicalPath] ?: error("Required SoundFont unavailable: "+File(path).name) },
                { hash -> catalog[hash] ?: error("Unknown saved specialist identity") },cancelled)
        }catch(t:Throwable){destination.deleteRecursively();throw t}
    }

    fun encode(files:Map<String,File>):JSONArray=JSONArray().apply {
        for((name,file) in files) {
            require(file.isFile)
            put(JSONObject().put("name",name).put("path",file.canonicalPath)
                .put("bytes",file.length()).put("modified",file.lastModified()))
        }
    }
    fun decode(array:JSONArray,folder:String):Map<String,File> {
        val prefix=File(context.filesDir,folder).canonicalPath+File.separator
        val result=linkedMapOf<String,File>()
        for(i in 0 until array.length()) {
            val entry=array.getJSONObject(i);val name=entry.getString("name")
            val file=File(entry.getString("path")).canonicalFile
            require(name.matches(Regex("[a-zA-Z0-9_-]+")) && name !in result &&
                file.path.startsWith(prefix) && file.isFile && file.length()==entry.getLong("bytes") &&
                file.lastModified()==entry.getLong("modified")) { "Project file missing or changed: $name" }
            result[name]=file
        }
        return result
    }
}
