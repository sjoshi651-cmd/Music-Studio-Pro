package com.musicstudiopro

import java.io.*

/** Refine only the designated parent. Never mix a parent together with its children. */
object StemRefinement {
    data class Plan(val active:Map<String,File>, val preserved:Map<String,File>)
    fun replace(base:Map<String,File>, parent:String, children:Map<String,File>, residual:File):Plan {
        require(parent in setOf("drums","other") && parent in base)
        require(children.isNotEmpty() && children.keys.none { it in base || it=="${parent}_residual" })
        require(children.keys.all { it.matches(Regex("[a-z0-9_-]+")) })
        val all=children.values.toList()+residual
        require(all.map { it.canonicalPath }.distinct().size==all.size)
        require(all.none { f -> base.values.any { it.canonicalFile==f.canonicalFile } })
        require(all.all { it.isFile && it.length()==base.getValue(parent).length() })
        val active=LinkedHashMap(base)
        active.remove(parent)
        active.putAll(children)
        active["${parent}_residual"]=residual
        return Plan(active,LinkedHashMap(base))
    }
    /** Exact sample-domain residual for canonical stereo PCM16 WAVs. Reject overflow rather than silently clip. */
    fun residual(parent:File, children:List<File>, output:File, cancelled:()->Boolean={false}) {
        require(children.isNotEmpty() && !output.exists())
        require(children.map { it.canonicalPath }.distinct().size==children.size)
        require(children.none { it.canonicalFile==parent.canonicalFile })
        require((children+parent).none { it.canonicalFile==output.canonicalFile })
        val inputs=mutableListOf<DataInputStream>()
        var created=false
        try {
            for(f in listOf(parent)+children) inputs.add(DataInputStream(f.inputStream().buffered()))
            val headers=inputs.map { stream -> ByteArray(44).also { stream.readFully(it) } }
            val header=headers.first()
            val b=java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            fun tag(offset:Int)=String(header,offset,4,Charsets.US_ASCII)
            require(tag(0)=="RIFF" && tag(8)=="WAVE" && tag(12)=="fmt " && tag(36)=="data")
            require(b.getInt(16)==16 && b.getShort(20).toInt()==1 && b.getShort(22).toInt()==2)
            require(b.getInt(24)==44100 && b.getInt(28)==176400 && b.getShort(32).toInt()==4 && b.getShort(34).toInt()==16)
            val bytes=b.getInt(40).toLong() and 0xffffffffL
            require(bytes>0 && bytes%4==0L && (b.getInt(4).toLong() and 0xffffffffL)==bytes+36)
            require((children+parent).all { it.length()==44+bytes } && headers.all { it.contentEquals(header) })
            check(output.createNewFile())
            created=true
            DataOutputStream(output.outputStream().buffered()).use { out ->
                out.write(header)
                var remaining=bytes/2
                while(remaining>0) {
                    check(!cancelled()) { "Cancelled" }
                    val count=minOf(remaining,8192L).toInt()
                    repeat(count) {
                        var value=java.lang.Short.reverseBytes(inputs[0].readShort()).toLong()
                        for(i in 1 until inputs.size) value-=java.lang.Short.reverseBytes(inputs[i].readShort()).toLong()
                        require(value in -32768L..32767L) { "Residual exceeds PCM16 range; preserve parent instead" }
                        out.writeShort(java.lang.Short.reverseBytes(value.toShort()).toInt())
                    }
                    remaining-=count
                }
            }
            check(output.length()==44+bytes)
        } catch(t:Throwable) {
            if(created) output.delete()
            throw t
        } finally { inputs.forEach { runCatching { it.close() } } }
    }
}
