package com.musicstudiopro

import android.content.Context

/** MDX23C is bundled in the release: restore the exact model offline.
 * Optional specialist network downloads remain in DriveRoformerDownloads.
 */
object ModelDownloadCatalog {
    data class Entry(val id:String,val title:String,val sha:String,val limit:Long)
    val entries=listOf(Entry("drum","MDX23C DrumSep (5 stems)",FiveStemDrumEngine.SHA,FiveStemDrumEngine.BYTES))
    class Paused:java.io.IOException("Model restore paused; retry from bundled asset")
    @Synchronized fun install(context:Context,entry:Entry,cancelled:()->Boolean,progress:(Long,Long)->Unit){
        require(entry in entries)
        if(cancelled())throw Paused()
        progress(0,entry.limit)
        val model=ModelManager(context).bundledDrum(cancelled)
        if(cancelled())throw Paused()
        require(model.length()==entry.limit)
        progress(entry.limit,entry.limit)
    }
}
