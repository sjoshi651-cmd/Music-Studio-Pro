package com.musicstudiopro

import java.io.File

/** Transactional refinement of an already separated six-stem track. */
class AdvancedStemPipeline {
    data class Result(val active:Map<String,File>,val preserved:Map<String,File>)
    companion object {
        // Direct stems and drum-family models are preserved in the library, not applied to other.
        val individualOther=setOf("accordion","banjo","bassoon","bells","cello","clarinet","congas","dobro","double-bass","flute","french-horn","glockenspiel","harmonica","harp","harpsichord","mandolin","marimba","oboe","organ","saxophone","sitar","synth","tambourine","timpani","triangle","trombone","trumpet","tuba","ukulele","viola","violin","wind-chimes")
        val groupOther=setOf("bowed_strings","brass","keys","percussion","strings","wind","woodwind")
        val groups=mapOf(
            "bowed_strings" to setOf("cello","double-bass","viola","violin"),
            "strings" to setOf("bowed_strings","cello","double-bass","viola","violin","harp","banjo","dobro","mandolin","sitar","ukulele"),
            "brass" to setOf("french-horn","trombone","trumpet","tuba"),
            "keys" to setOf("accordion","harpsichord","organ","synth"),
            "percussion" to setOf("bells","congas","glockenspiel","marimba","tambourine","timpani","triangle","wind-chimes"),
            "woodwind" to setOf("bassoon","clarinet","flute","oboe","saxophone"),
            "wind" to setOf("woodwind","brass","bassoon","clarinet","flute","oboe","saxophone","french-horn","trombone","trumpet","tuba","harmonica")
        )
        fun validateTargets(targets:List<String>){
            require(targets.distinct().size==targets.size)
            require(targets.all{it in individualOther || it in groupOther})
            for(t in targets)require(groups[t].orEmpty().none{it in targets}){"Overlapping group and individual target: $t"}
        }
    }
    fun refine(base:Map<String,File>,directory:File,drumModel:File?,models:List<RoformerEngine.Model>,cancelled:()->Boolean={false},progress:(String,Long,Long)->Unit={_,_,_->}):Result {
        require(base.keys==ModelManager.sources.toSet())
        validateTargets(models.map{it.target})
        require(models.none{it.diagnostic})
        require(directory.mkdirs())
        try {
            var active=LinkedHashMap(base)
            if(drumModel!=null){
                val children=DrumSepEngine().separate(drumModel,base.getValue("drums"),File(directory,"drums"),cancelled){a,b->progress("drums",a,b)}
                val residual=File(directory,"drums_residual.wav")
                StemRefinement.residual(base.getValue("drums"),children.values.toList(),residual,cancelled)
                active=LinkedHashMap(StemRefinement.replace(active,"drums",children,residual).active)
            }
            if(models.isNotEmpty()){
                val children=linkedMapOf<String,File>()
                for(model in models){
                    check(!cancelled())
                    val out=File(directory,model.target+".wav")
                    RoformerEngine().separate(model,base.getValue("other"),out,cancelled=cancelled){a,b->progress(model.target,a,b)}
                    children[model.target]=out
                }
                val residual=File(directory,"other_residual.wav")
                StemRefinement.residual(base.getValue("other"),children.values.toList(),residual,cancelled)
                active=LinkedHashMap(StemRefinement.replace(active,"other",children,residual).active)
            }
            return Result(active,LinkedHashMap(base))
        }catch(t:Throwable){directory.deleteRecursively();throw t}
    }
}
