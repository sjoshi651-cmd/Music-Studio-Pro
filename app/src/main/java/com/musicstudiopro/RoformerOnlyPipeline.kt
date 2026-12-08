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
                drums.keys!=DrumSepEngine.names.toSet()) return false
            if(!runCatching { validateOtherTargets(other.keys) }.isSuccess) return false
            val expected=(base.keys-"drums") + drums.keys + "drums_residual"
            val finalKeys=if(other.isEmpty()) expected else (expected-"other")+other.keys+"other_residual"
            if(active.keys!=finalKeys || active.values.map { it.canonicalPath }.distinct().size!=active.size) return false
            if(active.values.any { it.canonicalFile==base.getValue("drums").canonicalFile ||
                (other.isNotEmpty() && it.canonicalFile==base.getValue("other").canonicalFile) }) return false
            return (base.values+other.values+drums.values+active.values).all { AlignedWav.valid(it,44100,frames) }
        }
    }

    fun separate(uri:Uri,dir:File,targets:Set<String>,cancelled:()->Boolean={false},
        progress:(String,Long,Long)->Unit={_,_,_->}):Output {
        validateOtherTargets(targets)
        val pins=runCatching {
            JSONObject(context.assets.open("multi-roformer-approved.json").bufferedReader().use { it.readText() })
        }.getOrElse { error("BS-RoFormer SW Android verification is pending. No legacy fallback.") }
        val engine=MultiRoformerEngine()
        progress("Verifying SW model cache",0,0)
        val sw=engine.bundled(context,pins.getString("sw_manifest_sha256"),cancelled)
        return separateUsing(uri,dir,targets,sw,cancelled,progress)
    }

    internal fun separateUsing(uri:Uri,dir:File,targets:Set<String>,sw:MultiRoformerEngine.Model,
        cancelled:()->Boolean={false},progress:(String,Long,Long)->Unit={_,_,_->},
        candidateSpecialists:Map<String,RoformerEngine.Model>?=null):Output {
        validateOtherTargets(targets)
        fun memoryBoundary(stage:String) {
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
        val engine=MultiRoformerEngine()
        progress("Checking selected specialist models",0,0)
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
        progress("Verifying DrumSep model cache",0,0)
        val drum=BundledAssetCache.get(context,"models/drumsep_v2.onnx",File(context.filesDir,"ai-models/drumsep_v2.onnx"),cancelled)
        ModelManager.verifyDigest(drum,DrumSepEngine.SHA)
        require(dir.mkdirs())
        try {
            val input=File(dir,"source.wav")
            progress("Decoding source audio",0,0)
            val frames=engine.decode(context,uri,input,cancelled)
            require(dir.usableSpace >= (6L+targets.size+4+2)*(44+frames*4)+32L*1024*1024) { "Insufficient output storage." }
            memoryBoundary("SW")
            val base=engine.separate(sw,input,File(dir,"base"),cancelled){a,b->progress("1/3 BS-RoFormer SW",a,b)}
            require(base.keys==MultiRoformerEngine.swNames.toSet())
            input.delete()
            check(!cancelled())
            val otherDir=File(dir,"other")
            require(otherDir.mkdirs())
            val other=linkedMapOf<String,File>()
            var active=LinkedHashMap(base)
            for(model in models) {
                check(!cancelled())
                val file=File(otherDir,model.target+".wav")
                memoryBoundary("specialist "+model.target)
                progress("2/3 Other — "+model.target,0,frames)
                RoformerEngine().separate(model,base.getValue("other"),file,cancelled=cancelled){a,b->
                    progress("2/3 Other — "+model.target,a,b)
                }
                other[model.target]=file
            }
            if(other.isNotEmpty()) {
                val residual=File(otherDir,"other_residual.wav")
                StemRefinement.residual(base.getValue("other"),other.values.toList(),residual,cancelled)
                active=LinkedHashMap(StemRefinement.replace(active,"other",other,residual).active)
            }
            check(!cancelled())
            val drumDir=File(dir,"drums")
            memoryBoundary("DrumSep")
            progress("3/3 DrumSep — Drums only",0,frames)
            val drums=DrumSepEngine().separate(drum,base.getValue("drums"),drumDir,cancelled){a,b->progress("3/3 DrumSep — Drums only",a,b)}
            val drumResidual=File(drumDir,"drums_residual.wav")
            StemRefinement.residual(base.getValue("drums"),drums.values.toList(),drumResidual,cancelled)
            active=LinkedHashMap(StemRefinement.replace(active,"drums",drums,drumResidual).active)
            val result=Output(frames,base,other,drums,active)
            require(result.valid() && !cancelled())
            return result
        } catch(t:Throwable) { dir.deleteRecursively();throw t }
    }
}
