package com.musicstudiopro

import com.musicstudiopro.replacement.LocalMixSnapshot
import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import com.musicstudiopro.portable.PortableProjectManifest
import com.musicstudiopro.portable.ProjectDriveStorage
import com.musicstudiopro.portable.ProjectCloudOwner

/** Named offline snapshots. Audio is copied; immutable stems and MIDI are referenced. */
internal class ProjectStore(private val context: Context) {
    private val root = File(context.filesDir,"projects")
    data class Entry(val id:String,val name:String,val modified:Long,val revisionId:String?=null,val revisionModified:Long?=null) {
        fun label():String=name+" · "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(revisionModified?:modified))+
            (revisionId?.let{" · Revision "+it}?:" · Local "+id.take(8))
    }
    private data class RevisionOrigin(val projectId:String,val revisionId:String,val manifestSha:String,val modifiedMs:Long){
        fun json()=JSONObject().put("projectId",projectId).put("revisionId",revisionId)
            .put("manifestSha",manifestSha).put("modifiedMs",modifiedMs)
        fun matches(row:ProjectDriveStorage.CatalogEntry)=projectId==row.projectId && revisionId==row.revisionId &&
            manifestSha==row.manifestSha256
    }
    private companion object { val projectMutationLock=Any() }
    data class Loaded(val id:String,val audio:File,val state:JSONObject)
    private fun directory(id:String):File {
        require(id.matches(Regex("[0-9a-f-]{36}")))
        val dir=File(root,id)
        require(dir.canonicalFile.parentFile==root.canonicalFile && dir.canonicalFile.name==id)
        return dir
    }
    private fun manifest(dir:File)=AtomicFile(File(dir,"project.json"))
    private fun owner(dir:File):String?=File(dir,"cloud-owner").let{file->
        if(file.isFile && !java.nio.file.Files.isSymbolicLink(file.toPath()) && file.canonicalFile.parentFile==dir.canonicalFile && file.length() in 1L..255L)
            file.readText().takeIf{it.matches(Regex("[A-Za-z0-9_-]{1,255}"))} else null
    }
    private fun origin(m:PortableProjectManifest)=RevisionOrigin(m.projectId,m.revisionId,
        ProjectDriveStorage.sha(m.json.toByteArray(Charsets.UTF_8)),JSONObject(m.json).getLong("modifiedMs"))
    private fun revisionOrigin(dir:File,state:JSONObject):RevisionOrigin?=runCatching {
        if(owner(dir)==null)return@runCatching null
        val record=state.optJSONObject("cloudRevision")
        if(record!=null)RevisionOrigin(ProjectDriveStorage.uuid(record.getString("projectId")),
            ProjectDriveStorage.uuid(record.getString("revisionId")),ProjectDriveStorage.digest(record.getString("manifestSha")),record.getLong("modifiedMs"))
        else {
            // Before this update, a cloud import stored its exact revision and
            // manifest, but subsequent saves removed portableRevision. Never
            // infer provenance from the shared project UUID or title alone.
            val f=File(dir,"portable-import.json")
            if(state.optString("portableRevision").isBlank() || !f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath()) || f.length() !in 1L..4194304L ||
                f.canonicalFile.parentFile!=dir.canonicalFile)return@runCatching null
            val m=PortableProjectManifest.decode(f.readBytes())
            if(m.projectId==dir.name && m.revisionId==state.optString("portableRevision"))origin(m) else null
        }
    }.getOrNull()
    private fun logicalId(id:String,state:JSONObject):String =
        revisionOrigin(directory(id),state)?.projectId ?: state.optString("cloudProjectId").takeIf{it.isNotBlank()}
            ?.let{ProjectDriveStorage.uuid(it)} ?: id

    fun list():List<Entry> = root.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { dir ->
        runCatching {
            val state=JSONObject(manifest(directory(dir.name)).readFully().toString(Charsets.UTF_8))
            require(state.getInt("version")==1)
            val revision=revisionOrigin(dir,state)
            Entry(dir.name,state.getString("name"),state.getLong("modified"),revision?.revisionId,revision?.modifiedMs)
        }.getOrNull()
    }.sortedByDescending { it.modified }

    fun hasLocalIdentity(id:String):Boolean = directory(id).exists()

    /** Match authenticated owner + full logical project/revision IDs + verified
     * manifest digest. An old local copy without provenance is never guessed. */
    fun exactLocalRevisions(subject:String,rows:List<ProjectDriveStorage.CatalogEntry>):Map<Pair<String,String>,String>{
        val wanted=rows.associateBy{it.projectId to it.revisionId}
        val result=linkedMapOf<Pair<String,String>,String>()
        for(entry in list()){
            if(entry.revisionId==null)continue
            runCatching {
                val dir=directory(entry.id)
                if(owner(dir)!=subject)return@runCatching
                val saved=load(entry.id)
                val origin=revisionOrigin(dir,saved.state)?:return@runCatching
                val key=origin.projectId to origin.revisionId
                if(key in result || wanted[key]?.let{origin.matches(it)}!=true)return@runCatching
                // Verify the local file references before claiming offline availability.
                val output=saved.state.optJSONObject("output")?.let{o->
                    RoformerOnlyPipeline.Output(o.getLong("frames"),decode(o.getJSONArray("base"),"stems"),
                        decode(o.getJSONArray("other"),"stems"),decode(o.getJSONArray("drums"),"stems"),
                        decode(o.getJSONArray("active"),"stems")).also{require(it.valid())}
                }
                require(decode(saved.state.getJSONArray("midi"),"midi").all{it.key in output?.active.orEmpty() && MidiWriter.isComplete(it.value)})
                result[key]=entry.id
            }
        }
        return result
    }
    fun exactLocalRevision(subject:String,row:ProjectDriveStorage.CatalogEntry):String?=
        exactLocalRevisions(subject,listOf(row))[row.projectId to row.revisionId]

    fun isCloudRevision(id:String):Boolean=runCatching{revisionOrigin(directory(id),load(id).state)!=null}.getOrDefault(false)

    /** Once a first backup succeeds, the existing saved state is an exact
     * local revision. Re-backing up an older immutable revision must not
     * relabel or overwrite it; the new cloud revision can be restored separately. */
    fun savedStateToken(id:String)=ProjectDriveStorage.sha(load(id).state.toString().toByteArray(Charsets.UTF_8))
    fun recordCloudBackup(id:String,subject:String,m:PortableProjectManifest,expectedState:String):Boolean=synchronized(projectMutationLock){
        val saved=load(id);val dir=directory(id)
        if(ProjectDriveStorage.sha(saved.state.toString().toByteArray(Charsets.UTF_8))!=expectedState)return@synchronized false
        require(owner(dir)==subject && logicalId(id,saved.state)==m.projectId)
        val old=revisionOrigin(dir,saved.state)
        if(old!=null)return@synchronized old.revisionId==m.revisionId && old.manifestSha==origin(m).manifestSha
        saved.state.put("cloudProjectId",m.projectId).put("cloudRevision",origin(m).json())
        writeState(dir,saved.state)
        true
    }

    private fun writeState(dir:File,state:JSONObject){
        val atomic=manifest(dir);val out=atomic.startWrite()
        try{out.write(state.toString().toByteArray(Charsets.UTF_8));atomic.finishWrite(out)}
        catch(t:Throwable){atomic.failWrite(out);throw t}
    }

    fun hasSavedPending(raw:String):Boolean {
        fun identity(value:String):String = JSONObject(value).apply { remove("source") }.toString()
        return list().any { entry -> runCatching {
            val pending=load(entry.id).state.optString("pending")
            pending.isNotBlank() && identity(pending)==identity(raw)
        }.getOrDefault(false) }
    }

    fun save(existing:String?,name:String,source:Uri,state:JSONObject,session:LocalMixSnapshot.State?=null,cancelled:()->Boolean):Loaded=synchronized(projectMutationLock) {
        require(name.trim().length in 1..100) { "Enter a project name (1–100 characters)" }
        val prior=existing?.let{load(it)}
        val priorDir=prior?.let{directory(it.id)}
        val priorOwner=priorDir?.let{owner(it)}
        val fork=prior!=null && revisionOrigin(priorDir!!,prior.state)!=null
        val fresh=existing==null || fork
        val id=if(fresh)UUID.randomUUID().toString() else existing!!
        val dir=directory(id)
        if(fresh) check(dir.mkdirs()) { "Cannot create project" } else check(dir.isDirectory)
        val audio=File(dir,"source.audio")
        var created:File?=null
        try {
            if(fresh) {
                val input=context.contentResolver.openInputStream(if(fork)Uri.fromFile(prior!!.audio) else source)
                    ?: error("Cannot open original audio")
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
            }
            require(audio.isFile && audio.length()>0) { "Project source missing or empty" }
            if(cancelled()) throw java.util.concurrent.CancellationException()
            // A saved edit is a working version, never an exact cloud snapshot.
            state.remove("cloudRevision");state.remove("portableRevision");state.remove("cloudProjectId")
            if(prior!=null && priorOwner!=null){
                state.put("cloudProjectId",logicalId(prior.id,prior.state))
                if(fork)ProjectCloudOwner.bind(dir.canonicalFile,priorOwner)
            }
            state.put("version",1).put("name",name.trim()).put("modified",System.currentTimeMillis())
                .put("audioBytes",audio.length()).put("audioModified",audio.lastModified())
            if(cancelled())throw java.util.concurrent.CancellationException()
            state.remove("localMixSnapshot")
            if(session!=null){
                val record=LocalMixSnapshot.save(dir,session,cancelled)
                created=LocalMixSnapshot.folder(dir,record)
                state.put("localMixSnapshot",record)
            }
            if(cancelled())throw java.util.concurrent.CancellationException()
            writeState(dir,state)
            // Old snapshots are immutable until the new manifest is committed.
            if(!fresh)prior?.state?.optJSONObject("localMixSnapshot")?.let{record->
                runCatching{LocalMixSnapshot.folder(dir,record).takeIf{it!=created}?.deleteRecursively()}
            }
            Loaded(id,audio,state)
        } catch(t:Throwable) {
            if(fresh) dir.deleteRecursively() else created?.deleteRecursively()
            throw t
        }
    }

    fun loadLocalMix(saved:Loaded,frames:Long,active:Map<String,File>,whole:File?,midi:Set<String>,
        cancelled:()->Boolean):LocalMixSnapshot.State? =
        saved.state.optJSONObject("localMixSnapshot")?.let{
            LocalMixSnapshot.load(directory(saved.id),context.cacheDir,it,frames,active,whole,midi,cancelled)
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
            return com.musicstudiopro.portable.AndroidLegacyMigration.snapshot(logicalId(id,state),saved.audio.canonicalFile,state,destination.canonicalFile,
                { rows,folder -> decode(rows,folder) },
                { path -> fonts[File(path).canonicalPath] ?: error("Required SoundFont unavailable: "+File(path).name) },
                { hash -> catalog[hash] ?: error("Unknown saved specialist identity") },cancelled)
        }catch(t:Throwable){destination.deleteRecursively();throw t}
    }

    /** Publish a new project only after the archive and all local records validate.
     * An existing UUID is never replaced by a manual import. */
    fun bindCloudOwner(id:String,subject:String)=synchronized(projectMutationLock){
        load(id)
        ProjectCloudOwner.bind(directory(id).canonicalFile,subject)
    }

    private fun readPortable(snapshot:File):PortableProjectManifest{
        val manifestFile=File(snapshot,"manifest.json")
        require(manifestFile.length() in 1L..4194304L){"Missing or invalid project manifest"}
        return PortableProjectManifest.decode(manifestFile.readBytes())
    }

    fun importPortable(snapshot:File,cloudOwner:String?=null,cancelled:()->Boolean={false}):Loaded =
        synchronized(projectMutationLock){materializePortable(snapshot,readPortable(snapshot).projectId,cloudOwner,null,cancelled)}

    /** Cloud restores use separate local UUIDs, but preserve the portable
     * logical project ID for future backups and exports. Manual imports
     * retain the original no-overwrite behavior. */
    fun importCloudRevision(snapshot:File,row:ProjectDriveStorage.CatalogEntry,subject:String,
        cancelled:()->Boolean={false}):Loaded=synchronized(projectMutationLock){
        if(cancelled())throw java.util.concurrent.CancellationException()
        val imported=origin(readPortable(snapshot))
        require(imported.matches(row)){"Selected cloud revision identity or manifest changed; refresh"}
        exactLocalRevision(subject,row)?.let{return@synchronized load(it)}
        materializePortable(snapshot,UUID.randomUUID().toString(),subject,imported,cancelled)
    }

    private fun materializePortable(snapshot:File,id:String,cloudOwner:String?,origin:RevisionOrigin?,
        cancelled:()->Boolean):Loaded{
        val dir=directory(id)
        require(!dir.exists()) {"Project already exists; keep both versions until conflict handling is available"}
        check(root.isDirectory || root.mkdirs()){"Cannot create local projects folder"}
        val stage=java.nio.file.Files.createTempDirectory(root.toPath(),".portable-").toFile()
        val stemRoot=File(context.filesDir,"stems");val midiRoot=File(context.filesDir,"midi")
        val stemFolder=File(stemRoot,"portable-"+UUID.randomUUID());val midiFolder=File(midiRoot,"portable-"+UUID.randomUUID())
        var committed=false
        try {
            check(stemFolder.mkdirs() && midiFolder.mkdirs()){"Cannot create local stems or MIDI folders"}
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
            // Validate original audio through the platform before exposing it in Load Project.
            val audio=File(stage,"source.audio")
            android.media.MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(audio.absolutePath)
                require((retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?:0)>0) {"Original audio cannot be decoded"}
            }
            if(cancelled())throw java.util.concurrent.CancellationException()
            if(origin!=null){
                state.put("cloudProjectId",origin.projectId).put("cloudRevision",origin.json())
                // Recovery caches must not alias another local copy.
                state.put("session",id.replace("-","").repeat(2))
            }
            writeState(stage,state)
            if(cloudOwner!=null)ProjectCloudOwner.bind(stage.canonicalFile,cloudOwner)
            if(cancelled())throw java.util.concurrent.CancellationException()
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
