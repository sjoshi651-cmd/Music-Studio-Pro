package com.musicstudiopro

import java.io.File

/** Transactional refinement of an already separated six-stem track. */
class AdvancedStemPipeline {
    data class Result(val active:Map<String,File>,val preserved:Map<String,File>)
    companion object {
        // Every catalog target is routed to its corresponding base stem.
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
        val directRoutes = mapOf("acoustic-guitar" to "guitar","electric-guitar" to "guitar","guitar" to "guitar",
            "back-vocal" to "vocals","lead-vocal" to "vocals","vocal" to "vocals",
            "bass" to "bass","digital-piano" to "piano","piano" to "piano",
            "drums" to "drums","hh" to "drums","kick" to "drums","snare" to "drums","toms" to "drums")
        val allTargets = individualOther + groupOther + directRoutes.keys
        fun parentFor(target:String):String = directRoutes[target] ?: "other".also {
            require(target in individualOther || target in groupOther) { "Unknown model target: $target" }
        }
        fun outputName(target:String):String = if (target in ModelManager.sources) target+"_refined" else target
        fun validateTargets(targets:List<String>, drumSep:Boolean = false){
            require(targets.distinct().size==targets.size)
            require(targets.all{it in allTargets})
            require(!drumSep || targets.none { parentFor(it)=="drums" }) { "Select DrumSep or specialist drum models, not both" }
            for ((parent,entries) in targets.groupBy(::parentFor)) {
                val whole = if(parent=="vocals") "vocal" else parent
                require(entries.size<=1 || whole !in entries) { "Overlapping full-parent and child models: $parent" }
            }
            for(t in targets)require(groups[t].orEmpty().none{it in targets}){"Overlapping group and individual target: $t"}
        }
    }
    fun refine(base:Map<String,File>,directory:File,drumModel:File?,models:List<RoformerEngine.Model>,cancelled:()->Boolean={false},progress:(String,Long,Long)->Unit={_,_,_->}):Result {
        require(base.keys==ModelManager.sources.toSet())
        validateTargets(models.map{it.target},drumModel!=null)
        require(models.none{it.diagnostic})
        require(directory.mkdirs())
        try {
            var active=LinkedHashMap(base)
            if(drumModel!=null){
                val children=FiveStemDrumEngine().separate(drumModel,base.getValue("drums"),File(directory,"drums"),cancelled){a,b->progress("drums",a,b)}
                val residual=File(directory,"drums_residual.wav")
                StemRefinement.residual(base.getValue("drums"),children.values.toList(),residual,cancelled)
                active=LinkedHashMap(StemRefinement.replace(active,"drums",children,residual).active)
            }
            for ((parent, selected) in models.groupBy { parentFor(it.target) }.toSortedMap()) {
                val children=linkedMapOf<String,File>()
                for(model in selected){
                    if(cancelled())throw java.util.concurrent.CancellationException()
                    val name=outputName(model.target)
                    val out=File(directory,name+".wav")
                    RoformerEngine().separate(model,base.getValue(parent),out,cancelled=cancelled){a,b->progress(model.target,a,b)}
                    children[name]=out
                }
                val residual=File(directory,parent+"_residual.wav")
                StemRefinement.residual(base.getValue(parent),children.values.toList(),residual,cancelled)
                active=LinkedHashMap(StemRefinement.replace(active,parent,children,residual).active)
            }
            return Result(active,LinkedHashMap(base))
        }catch(t:Throwable){directory.deleteRecursively();throw t}
    }
}
