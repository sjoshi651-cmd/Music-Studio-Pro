package com.musicstudiopro.sfz

import java.io.File

/** Never recategorize leakage as the target drum. The current E-GMD model
 * estimates only these GM classes, not every possible articulation. */
internal object DrumStemPolicy {
    val allNotes=setOf(36,38,48,42,51,53,49,75)
    val parts=listOf("kick","snare","toms","hh","cymbals","ride","crash","drums_residual")
    fun notes(id:String):Set<Int> = when(id) {
        "drums","drums_residual"->allNotes
        "kick"->setOf(36)
        "snare"->setOf(38)
        "toms"->setOf(48)
        "hh"->setOf(42)
        "cymbals"->setOf(51,53,49)
        "ride"->setOf(51,53)
        "crash"->setOf(49)
        else->error("Not a supported drum stem: "+id)
    }
    fun label(id:String)=when(id) {
        "drums"->"BS-RoFormer Drums"
        "hh"->"Hi-Hat"
        "drums_residual"->"Drums Residual"
        else->id.replaceFirstChar{it.uppercase()}
    }
    fun threshold(id:String)=if(id=="drums_residual")0.80f else 0.50f
}

/** The project's active topology remains unchanged. Whole drums is an
 * alternate *session-only* audio route, not an added portable project track.
 * Both group preview and full export use this same exclusive selection. */
internal class DrumStemRouting(active:Map<String,File>,preservedParent:File?) {
    private val active=active.toMap()
    val partIds:Set<String> = if("drums_residual" in active) DrumStemPolicy.parts.filter{it in active}.toSet() else emptySet()
    val whole:File?=active["drums"]?:preservedParent.takeIf{partIds.isNotEmpty()}
    val split=partIds.isNotEmpty()
    val canChooseWhole=whole!=null
    init{
        require(!split||"drums" !in active){"Parent and children must not be active together"}
        require(!split||partIds.size>1)
        require(preservedParent==null||active.values.none{it.canonicalFile==preservedParent.canonicalFile}){"Preserved parent aliases an active stem"}
    }
    fun source(id:String):File?=if(id=="drums")whole else active[id]?.takeIf{id in partIds}
    fun drumIds(wholeMode:Boolean):Set<String> =
        if(wholeMode && whole!=null)setOf("drums") else if(split)partIds else if(whole!=null)setOf("drums") else emptySet()
    fun visible(wholeMode:Boolean):Map<String,File> {
        if(wholeMode && split && whole!=null)
            return active.filterKeys{it !in partIds}+("drums" to whole)
        return active
    }
    // Persist only original active project IDs. UI whole-parent selection is
    // projected from those IDs; no invalid virtual ID reaches the cloud format.
    fun logicalIncluded(wholeMode:Boolean,included:Set<String>):Set<String>{
        require(included.all{it in active})
        return if(wholeMode&&split&&whole!=null)
            (included-partIds)+(if(included.any{it in partIds})setOf("drums")else emptySet())
        else included
    }
    fun persistedIncluded(wholeMode:Boolean,included:Set<String>):Set<String> =
        if(wholeMode&&split&&whole!=null&&included.any{it in partIds}) (included-partIds)+partIds else included.toSet()
    fun setIncluded(wholeMode:Boolean,included:MutableSet<String>,id:String,checked:Boolean){
        require(id in visible(wholeMode))
        val ids=if(wholeMode&&split&&id=="drums")partIds else setOf(id)
        if(checked)included.addAll(ids) else included.removeAll(ids)
    }
    fun route(wholeMode:Boolean,selected:Set<String>,replaced:Map<String,File>):Map<String,File>{
        val visible=visible(wholeMode)
        require(selected.all{it in visible})
        val routed=visible.filterKeys{it in selected}.mapValues{(id,file)->replaced[id]?:file}
        require(!("drums" in routed && routed.keys.any{it in partIds}))
        require(routed.values.map{it.canonicalPath}.distinct().size==routed.size)
        return routed
    }
}
