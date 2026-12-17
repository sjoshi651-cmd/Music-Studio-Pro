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

    /** Publish a new project only after the archive and all local records validate.
     * An existing UUID is never replaced by a manual import. */
    fun bindCloudOwner(id:String,subject:String){
        load(id)
        com.musicstudiopro.portable.ProjectCloudOwner.bind(directory(id).canonicalFile,subject)
    }

    fun importPortable(snapshot:File,cloudOwner:String?=null,copyAsNew:Boolean=false,cancelled:()->Boolean={false}):Loaded {
        val manifestFile=File(snapshot,"manifest.json")
        require(manifestFile.length() in 1L..4194304L)
        val portable=com.musicstudiopro.portable.PortableProjectManifest.decode(manifestFile.readBytes())
        val id=if(copyAsNew) UUID.randomUUID().toString() else portable.projectId
        val dir=directory(id)
        require(!dir.exists()) {"Project already exists; keep both versions until conflict handling is available"}
        check(root.isDirectory || root.mkdirs())
        val stage=java.nio.file.Files.createTempDirectory(root.toPath(),".portable-").toFile()
        val stemRoot=File(context.filesDir,"stems");val midiRoot=File(context.filesDir,"midi")
        val stemFolder=File(stemRoot,"portable-"+UUID.randomUUID());val midiFolder=File(midiRoot,"portable-"+UUID.randomUUID())
        var committed=false
        try {
            check(stemFolder.mkdirs() && midiFolder.mkdirs())
            val synthesis=com.musicstudiopro.replacement.InstrumentSynthesis(context)
            val registry=com.musicstudiopro.soundpacks.ReservedSoundFonts(context)
            val fonts by lazy { synthesis.soundFonts(cancelled).associateBy{registry.digest(it,cancelled)} }
            val catalog by lazy { DriveRoformerDownloads.parseCatalog(context.assets.open("private-model-catalog.json").bufferedReader().use{it.readText()}).associate{it.target to it.sha} }
            val state=com.musicstudiopro.portable.AndroidPortableImport.materialize(snapshot,stage,stemFolder,midiFolder,{encode(it)},
                { frames,base,other,drums,active -> require(RoformerOnlyPipeline.Output(frames,base,other,drums,active).valid()) {"This refinement layout is not supported by Android; original archive preserved"} },
                { MidiWriter.isComplete(it) },
                { digest,_,bank,program ->
                    val font=fonts[digest] ?: error("Install the exact SoundFont before importing: "+digest)
                    require(synthesis.presets(font).any{it.bank==bank && it.program==program}) {"Required preset missing"}
                    font
                },
                { target -> catalog[target] ?: error("Unknown specialist target") },cancelled)
            if(copyAsNew){
                state.put("name",state.getString("name").take(86)+" (cloud copy)")
                state.put("session",UUID.randomUUID().toString().replace("-","")+UUID.randomUUID().toString().replace("-",""))
            }
            // Validate original audio through the platform before exposing it in Load Project.
            val audio=File(stage,"source.audio")
            android.media.MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(audio.absolutePath)
                require((retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?:0)>0) {"Original audio cannot be decoded"}
            }
            if(cancelled())throw java.util.concurrent.CancellationException()
            val atomic=manifest(stage);val stream=atomic.startWrite()
            try{stream.write(state.toString().toByteArray(Charsets.UTF_8));atomic.finishWrite(stream)}
            catch(t:Throwable){atomic.failWrite(stream);throw t}
            if(cloudOwner!=null)com.musicstudiopro.portable.ProjectCloudOwner.bind(stage.canonicalFile,cloudOwner)
            java.nio.file.Files.move(stage.toPath(),dir.toPath())
            committed=true
            return load(id)
        }finally{
            stage.deleteRecursively()
            if(!committed){stemFolder.deleteRecursively();midiFolder.deleteRecursively()}
        }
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
