package com.musicstudiopro.sfz

import java.io.*
import kotlin.math.roundToLong
import kotlin.math.roundToInt

/** Bounded Standard MIDI File parser. GM drums are channel 10 (zero-based 9).
 * Convert ticks using the actual tempo map, not a beat-grid quantizer. */
internal object DrumMidi {
    const val RATE=44100
    const val MAX_FILE=16*1024*1024
    data class Event(val frame:Long,val note:Int,val velocity:Int,val on:Boolean)
    data class Hit(val seconds:Double,val key:Int,val velocity:Int)
    private data class Raw(val tick:Long,val order:Int,val status:Int,val a:Int,val b:Int)
    fun read(file:File,frames:Long):List<Event> {
        require(file.isFile && file.length() in 26L..MAX_FILE.toLong()) {"Invalid or oversized drum MIDI"}
        require(frames>0)
        val events=ArrayList<Raw>()
        DataInputStream(file.inputStream().buffered()).use { d ->
            require(d.readInt()==0x4d546864 && d.readInt()==6) {"Unsupported MIDI header"}
            val format=d.readUnsignedShort();val tracks=d.readUnsignedShort();val division=d.readUnsignedShort()
            require(format in 0..1 && tracks in 1..128 && (format!=0 || tracks==1) && division in 1..32767) {"Use PPQ MIDI format 0 or 1"}
            for(track in 0 until tracks) {
                require(d.readInt()==0x4d54726b) {"Missing MIDI track"}
                val size=d.readInt();require(size in 4..MAX_FILE)
                val bytes=ByteArray(size);d.readFully(bytes)
                var pos=0;var tick=0L;var running=0;var ended=false
                fun read():Int { require(pos<bytes.size) {"Truncated MIDI"};return bytes[pos++].toInt() and 255 }
                fun vlq():Int {var n=0;repeat(4){val v=read();n=(n shl 7) or (v and 127);if(v<128)return n};error("Invalid MIDI delta")}
                fun data():Int=read().also {require(it<128) {"Invalid MIDI data"}}
                while(pos<bytes.size) {
                    tick+=vlq().toLong();require(tick<=Int.MAX_VALUE.toLong()*128)
                    val next=read()
                    val status=if(next>=128)next else {require(running in 128..239);pos--;running}
                    when {
                        status==255 -> {
                            running=0
                            val kind=read();val length=vlq();require(length<=bytes.size-pos)
                            if(kind==81) {
                                require(length==3)
                                val tempo=(read() shl 16) or (read() shl 8) or read()
                                require(tempo>0);events.add(Raw(tick,events.size,255,tempo,0))
                            } else {
                                pos+=length
                                if(kind==47){require(length==0 && pos==bytes.size);ended=true;break}
                            }
                        }
                        status==240 || status==247 -> {running=0;val n=vlq();require(n<=bytes.size-pos);pos+=n}
                        status in 128..239 -> {
                            running=status
                            val type=status and 240
                            val a=data();val b=if(type==192 || type==208)0 else data()
                            if((status and 15)==9 && (type==128 || type==144))events.add(Raw(tick,events.size,type,a,b))
                        }
                        else -> error("Unsupported MIDI event")
                    }
                    require(events.size<=500000) {"Too many MIDI events"}
                }
                require(ended) {"Incomplete MIDI track"}
            }
            require(d.read()==-1) {"Unexpected trailing MIDI data"}
            var last=0L;var time=0.0;var tempo=500000
            val out=ArrayList<Event>()
            for(event in events.sortedWith(compareBy<Raw>{it.tick}.thenBy{it.order})) {
                time+=(event.tick-last).toDouble()*tempo/division
                last=event.tick
                if(event.status==255)tempo=event.a
                else {
                    val f=(time*RATE/1_000_000.0).roundToLong()
                    if(f<frames)out.add(Event(f,event.a,event.b,event.status==144 && event.b>0))
                    else require(event.status==128 || event.b==0) {"Drum MIDI has notes beyond the song length"}
                }
            }
            require(out.any{it.on}) {"No GM drum notes on MIDI channel 10"}
            return out
        }
    }
    /** Transcription hits are encoded at 960 PPQ; no beat snapping. */
    fun write(hits:List<Hit>,output:File,frames:Long,referenceBpm:Double?=null) {
        require(hits.isNotEmpty() && hits.size<=250000 && frames>0)
        data class Timed(val tick:Long,val note:Int,val velocity:Int,val on:Boolean)
        val timed=ArrayList<Timed>()
        // A reference tempo label is useful to MIDI editors. Convert seconds
        // with the exact same tempo value, so it cannot change playback speed.
        // Local tempo changes/groove remain in absolute event timestamps.
        val tempo=(60_000_000.0/(DrumRhythmAlignment.validBpm(referenceBpm)?:120.0)).roundToInt()
        val ticksPerSecond=960_000_000.0/tempo
        val duration=(0.050*ticksPerSecond).roundToLong().coerceAtLeast(1)
        val finalTick=(((frames-1).toDouble()/RATE)*ticksPerSecond).toLong()
        val previous=HashMap<Int,Timed>()
        for(hit in hits.sortedBy{it.seconds}) {
            require(hit.seconds.isFinite() && hit.seconds>=0 && hit.seconds*RATE<frames)
            require(hit.key in 0..127 && hit.velocity in 1..127)
            val t=(hit.seconds*ticksPerSecond).roundToLong().coerceAtMost(finalTick)
            // End a held note before repeating its key; never let an old
            // note-off cut the following drum hit. Preserve every onset.
            previous.remove(hit.key)?.let{old->
                timed.add(Timed(minOf(old.tick+duration,t),hit.key,0,false))
            }
            val note=Timed(t,hit.key,hit.velocity,true)
            timed.add(note);previous[hit.key]=note
        }
        previous.values.forEach{timed.add(Timed(it.tick+duration,it.note,0,false))}
        val track=ByteArrayOutputStream()
        fun delta(value:Long) {
            require(value in 0..0x0fffffffL)
            var v=value;val b=ArrayList<Int>();b.add((v and 127).toInt());v=v shr 7
            while(v>0){b.add(((v and 127) or 128).toInt());v=v shr 7}
            b.asReversed().forEach{track.write(it)}
        }
        track.write(byteArrayOf(0,0xff.toByte(),0x51,3,(tempo shr 16).toByte(),(tempo shr 8).toByte(),tempo.toByte()))
        var last=0L
        for(e in timed.sortedWith(compareBy<Timed>{it.tick}.thenBy{it.on})) {
            delta(e.tick-last);track.write(if(e.on)0x99 else 0x89);track.write(e.note);track.write(e.velocity);last=e.tick
        }
        track.write(byteArrayOf(0,0xff.toByte(),0x2f,0))
        require(!output.exists())
        val tmp=File.createTempFile("drum-midi-", ".part",output.parentFile)
        try {
            DataOutputStream(tmp.outputStream()).use { d ->
                d.writeInt(0x4d546864);d.writeInt(6);d.writeShort(0);d.writeShort(1);d.writeShort(960)
                d.writeInt(0x4d54726b);d.writeInt(track.size());track.writeTo(d)
            }
            java.nio.file.Files.move(tmp.toPath(),output.toPath())
        }finally{tmp.delete()}
    }
}
