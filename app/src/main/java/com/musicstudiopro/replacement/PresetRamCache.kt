package com.musicstudiopro.replacement

import java.io.File
import java.util.concurrent.CancellationException

/** Process RAM only. Keep the parsed metadata for unchanged files, never
 * store samples, decoded audio or a persistent index. A full successful scan
 * is published atomically; cancellation never publishes a partial catalog. */
internal class PresetRamCache<T> {
    private data class Stamp(val path:String,val bytes:Long,val modified:Long)
    private data class Record<T>(val stamp:Stamp,val values:List<T>)
    private var scope:String?=null
    private var records=emptyMap<String,Record<T>>()
    private var generation=0L
    @Synchronized fun clear(){generation++;records=emptyMap();scope=null}
    fun read(files:List<File>,identityScope:String,force:Boolean=false,
        cancelled:()->Boolean={false},parse:(File)->List<T>):List<T>{
        val (version,old)=synchronized(this){generation to (if(!force&&scope==identityScope)records else emptyMap())}
        val next=linkedMapOf<String,Record<T>>()
        for(file in files){
            if(cancelled())throw CancellationException()
            if(!file.isFile)continue
            val path=file.canonicalPath
            if(path in next)continue
            val stamp=Stamp(path,file.length(),file.lastModified())
            val existing=old[path]?.takeIf{it.stamp==stamp}
            val record=existing?:Record(stamp,parse(file).toList())
            if(cancelled())throw CancellationException()
            require(file.isFile&&file.length()==stamp.bytes&&file.lastModified()==stamp.modified){"SoundFont library changed during scan. Refresh and try again."}
            next[path]=record
        }
        if(cancelled())throw CancellationException()
        synchronized(this){if(generation==version){generation++;records=next;scope=identityScope}}
        return next.values.flatMap{it.values}
    }
}
