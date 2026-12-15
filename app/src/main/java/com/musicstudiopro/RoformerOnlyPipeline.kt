package com.musicstudiopro

import android.content.Context
import android.net.Uri
import com.musicstudiopro.replacement.AlignedWav
import org.json.JSONObject
import java.io.File

/** SW base -> selected audited Other specialists -> DrumSep on original Drums.
 * No Mega inference or legacy separator is used. Parent tracks are replaced,
 * never added alongside children in the active mix. */
internal class RoformerOnlyPipeline(private val context:Context) {
    companion object {
        val otherTargets=AdvancedStemPipeline.individualOther+AdvancedStemPipeline.groupOther

        private fun leaves(target:String):Set<String> =
            AdvancedStemPipeline.groups[target]?.flatMap { leaves(it) }?.toSet() ?: setOf(target)

        fun validateOtherTargets(targets:Collection<String>) {
            require(targets.size==targets.distinct().size && targets.all { it in otherTargets }) {
                "Stage 2 accepts only unique Other specialist targets"
            }
            val seen=mutableSetOf<String>()
            for(target in targets) {
                val instruments=leaves(target)
                require(instruments.none { it in seen }) { "Overlapping specialist group or instrument: $target" }
                seen.addAll(instruments)
            }
        }

        /** Explicit choices have priority; automatic detection never silently adds an overlapping group. */
        fun selectTargets(explicit:Set<String>, detected:Set<String>):Set<String> {
            validateOtherTargets(explicit)
            val selected=explicit.toMutableSet()
            for(target in detected.filter { it in otherTargets }.sortedWith(
                compareBy<String> { it in AdvancedStemPipeline.groupOther }.thenBy { it })) {
                if(target !in selected && runCatching { validateOtherTargets(selected+target) }.isSuccess)
                    selected.add(target)
            }
            return selected
        }
    }

    data class Output(val frames:Long,val base:Map<String,File>,val other:Map<String,File>,
                      val drums:Map<String,File>,val active:Map<String,File>) {
        fun valid():Boolean {
            if(frames<=0 || base.keys!=MultiRoformerEngine.swNames.toSet() ||
                (drums.isNotEmpty() && drums.keys!=DrumSepEngine.names.toSet() && drums.keys!=Mdx23cDrumEngine.names.toSet())) return false
            if(!runCatching { validateOtherTargets(other.keys) }.isSuccess) return false
            val expected=base.toMutableMap()
            if(other.isNotEmpty()) {
                expected.remove("other")
                expected.putAll(other)
                expected["other_residual"]=active["other_residual"] ?: return false
            }
            if(drums.isNotEmpty()) {
                expected.remove("drums")
                expected.putAll(drums)
                expected["drums_residual"]=active["drums_residual"] ?: return false
            }
            if(active!=expected || active.values.map { it.canonicalPath }.distinct().size!=active.size) return false
            val all=base.values+other.values+drums.values+active.values
            if(active.values.any { f -> base.any { (name,parent) -> name !in active && f.canonicalFile==parent.canonicalFile } }) return false
            return all.all { AlignedWav.valid(it,44100,frames) }
        }
    }

    private fun memoryBoundary(stage:String,cancelled:()->Boolean) {
            if(cancelled()) throw java.util.concurrent.CancellationException()
            // Previous native session and tensors have already left their use blocks.
            // Request collection of unreachable Java arrays and direct input buffers.
            Runtime.getRuntime().gc()
            val manager=context.getSystemService(android.app.ActivityManager::class.java)
            val info=android.app.ActivityManager.MemoryInfo()
            manager.getMemoryInfo(info)
            android.util.Log.i("RoformerMemory","$stage availableMiB=${info.availMem/1048576} lowMemory=${info.lowMemory} nativeHeapMiB=${android.os.Debug.getNativeHeapAllocatedSize()/1048576}")
            check(!info.lowMemory) { "Android reports low available memory before $stage. Close other apps and retry." }
        }

    fun separateBase(uri:Uri,dir:File,cancelled:()->Boolean={false},
        progress:(String,Long,Long)->Unit={_,_,_->}):Output {
        val pins=runCatching {
            JSONObject(context.assets.open("multi-roformer-approved.json").bufferedReader().use { it.readText() })
        }.getOrElse { error("BS-RoFormer SW Android verification is pending. No legacy fallback.") }
        progress("Verifying SW model cache",0,0)
        val sw=MultiRoformerEngine().bundled(context,pins.getString("sw_manifest_sha256"),cancelled)
        return baseUsing(uri,dir,sw,cancelled,progress)
    }

    internal fun baseUsing(uri:Uri,dir:File,sw:MultiRoformerEngine.Model,
        cancelled:()->Boolean={false},progress:(String,Long,Long)->Unit={_,_,_->}):Output {
        require(dir.mkdirs())
        try {
            val engine=MultiRoformerEngine(context=context.applicationContext)
            val input=File(dir,"source.wav")
            progress("Decoding source audio",0,0)
            val frames=engine.decode(context,uri,input,cancelled)
            SwSessionPool.clearOther()
            memoryBoundary("SW",cancelled)
            val base=engine.separate(sw,input,File(dir,"base"),cancelled){a,b->progress("1/3 BS-RoFormer SW",a,b)}
            input.delete()
            return Output(frames,base,emptyMap(),emptyMap(),base).also { require(it.valid() && !cancelled()) }
        } catch(t:Throwable) { dir.deleteRecursively();throw t }
    }

    fun refineOther(previous:Output,dir:File,targets:Set<String>,cancelled:()->Boolean={false},
        progress:(String,Long,Long)->Unit={_,_,_->}):Output =
        otherUsing(previous,dir,targets,cancelled,progress,null)

    internal fun otherUsing(previous:Output,dir:File,targets:Set<String>,
        cancelled:()->Boolean={false},progress:(String,Long,Long)->Unit={_,_,_->},
        candidateSpecialists:Map<String,RoformerEngine.Model>?=null):Output {
        SwSessionPool.retainOnlyOther()
        require(previous.valid())
        validateOtherTargets(targets)
        require(targets.isNotEmpty()) { "Select at least one Other specialist model first." }
        if(previous.other.keys==targets) return previous
        val frames=previous.frames
        progress("Checking selected Other specialist models",0,0)
        val catalog=DriveRoformerDownloads.parseCatalog(context.assets.open("private-model-catalog.json").bufferedReader().use { it.readText() })
            .associateBy { it.target }
        val installed=RoformerModelStore(context).installed()
        val models=if(candidateSpecialists!=null) {
            // Internal fixture injection only; public separate() always uses the pinned catalog.
            require(candidateSpecialists.keys==targets)
            targets.sorted().map { target -> candidateSpecialists.getValue(target).also { model ->
                require(model.target==target && !model.diagnostic && model.spec.samples==176400)
                ModelManager.verifyDigest(model.file,model.sha)
            } }
        } else targets.sorted().map { target ->
            val entry=catalog.getValue(target)
            val model=installed.firstOrNull { it.target==target && it.sha==entry.sha && !it.diagnostic }
                ?: error("Install the audited $target model in Download AI models.")
            require(model.file.length()==entry.bytes)
            ModelManager.verifyDigest(File(model.file.parentFile,"manifest.json"),entry.manifestSha)
            ModelManager.verifyDigest(model.file,entry.sha)
            model
        }

        require(dir.mkdirs())
        try {
            require(dir.usableSpace >= (targets.size+1L)*(44+frames*4)+32L*1024*1024) { "Insufficient output storage." }
            val other=linkedMapOf<String,File>()
            for(model in models) {
                SwSessionPool.retainOnlyPath(model.file.canonicalPath)
                memoryBoundary("specialist "+model.target,cancelled)
                val file=File(dir,model.target+".wav")
                progress("2/3 Other — "+model.target,0,frames)
                RoformerEngine(context.applicationContext).separate(model,previous.base.getValue("other"),file,cancelled=cancelled){a,b->
                    progress("2/3 Other — "+model.target,a,b)
                }
                other[model.target]=file
            }
            val residual=File(dir,"other_residual.wav")
            StemRefinement.residual(previous.base.getValue("other"),other.values.toList(),residual,cancelled)
            val active=previous.active.filterKeys { it !in previous.other.keys && it!="other_residual" }.toMutableMap()
            active["other"]=previous.base.getValue("other")
            val replaced=StemRefinement.replace(active,"other",other,residual).active
            return Output(frames,previous.base,other,previous.drums,replaced).also { require(it.valid() && !cancelled()) }
        } catch(t:Throwable) { dir.deleteRecursively();throw t }
    }

    fun refineDrums(previous:Output,dir:File,cancelled:()->Boolean={false},
        progress:(String,Long,Long)->Unit={_,_,_->}):Output {
        SwSessionPool.clear()
        require(previous.valid())
        if(previous.drums.isNotEmpty()) return previous
        progress("Verifying DrumSep model cache",0,0)
        val drum=BundledAssetCache.get(context,"models/drumsep_v2.onnx",File(context.filesDir,"ai-models/drumsep_v2.onnx"),cancelled)
        ModelManager.verifyDigest(drum,DrumSepEngine.SHA)
        val frames=previous.frames
        require(dir.parentFile?.isDirectory==true && !dir.exists())
        try {
            memoryBoundary("DrumSep",cancelled)
            progress("3/3 DrumSep — Drums only",0,frames)
            val drums=DrumSepEngine().separate(drum,previous.base.getValue("drums"),dir,cancelled){a,b->progress("3/3 DrumSep — Drums only",a,b)}
            val residual=File(dir,"drums_residual.wav")
            StemRefinement.residual(previous.base.getValue("drums"),drums.values.toList(),residual,cancelled)
            val active=StemRefinement.replace(previous.active,"drums",drums,residual).active
            return Output(frames,previous.base,previous.other,drums,active).also { require(it.valid() && !cancelled()) }
        } catch(t:Throwable) { dir.deleteRecursively();throw t }
    }

    /** Candidate-only route for testing the real parent replacement before release activation. */
    internal fun refineDrumsMdx23c(previous:Output,dir:File,model:File,cancelled:()->Boolean={false},
        progress:(String,Long,Long)->Unit={_,_,_->}):Output {
        SwSessionPool.clear()
        require(previous.valid() && previous.drums.isEmpty())
        require(dir.parentFile?.isDirectory==true && !dir.exists())
        try {
            memoryBoundary("MDX23C DrumSep",cancelled)
            val drums=Mdx23cDrumEngine().separate(model,previous.base.getValue("drums"),dir,cancelled){a,b->progress("3/3 MDX23C — Drums only",a,b)}
            val residual=File(dir,"drums_residual.wav")
            StemRefinement.residual(previous.base.getValue("drums"),drums.values.toList(),residual,cancelled)
            val active=StemRefinement.replace(previous.active,"drums",drums,residual).active
            return Output(previous.frames,previous.base,previous.other,drums,active).also{require(it.valid() && !cancelled())}
        }catch(t:Throwable){dir.deleteRecursively();throw t}
    }

    // Integration test convenience: exercise exactly the same independently callable operations.
    internal fun separateUsing(uri:Uri,dir:File,targets:Set<String>,sw:MultiRoformerEngine.Model,
        cancelled:()->Boolean={false},progress:(String,Long,Long)->Unit={_,_,_->},
        candidateSpecialists:Map<String,RoformerEngine.Model>?=null):Output {
        require(dir.mkdirs())
        try {
            val base=baseUsing(uri,File(dir,"sw"),sw,cancelled,progress)
            val other=if(targets.isEmpty()) base else otherUsing(base,File(dir,"other"),targets,cancelled,progress,candidateSpecialists)
            return refineDrums(other,File(dir,"drums"),cancelled,progress)
        } catch(t:Throwable) { dir.deleteRecursively();throw t }
    }
}
