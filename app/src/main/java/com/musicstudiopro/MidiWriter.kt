package com.musicstudiopro

import java.io.File
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.math.roundToLong

object MidiWriter {
    /** Verify the exact single-track format emitted by this writer before reusing a saved file. */
    fun isComplete(file: File): Boolean = runCatching {
        if (!file.isFile || file.length() < 26) return false
        java.io.RandomAccessFile(file,"r").use { input ->
            fun tag() = ByteArray(4).also { input.readFully(it) }.toString(Charsets.US_ASCII)
            require(tag() == "MThd" && input.readInt() == 6)
            require(input.readUnsignedShort() == 0 && input.readUnsignedShort() == 1)
            require(input.readUnsignedShort() == 960 && tag() == "MTrk")
            val bytes = input.readInt().toLong() and 0xffffffffL
            require(bytes >= 4 && file.length() == 22 + bytes)
            input.seek(file.length()-4)
            require(input.readInt() == 0x00ff2f00)
            true
        }
    }.getOrDefault(false)

    private data class Event(val tick: Long, val order: Int, val bytes: ByteArray)
    fun write(notes: List<BasicPitchEngine.Note>, output: File, bpm: Double = 120.0, key: String? = null) {
        require(bpm.isFinite() && bpm in 20.0..300.0)
        val ppq = 960
        val tempo = (60000000.0/bpm).roundToLong()
        fun tick(seconds: Double) = (seconds*1000000*ppq/tempo).roundToLong()
        val events = mutableListOf<Event>()
        fun event(t: Long, order: Int, vararg bytes: Int) {
            events.add(Event(t,order,ByteArray(bytes.size){bytes[it].toByte()}))
        }
        event(0,0,0xff,0x51,3,(tempo shr 16).toInt(),(tempo shr 8).toInt(),tempo.toInt())
        val match = key?.trim()?.let { Regex("^([A-G][#b]?)\\s+(major|minor)$", RegexOption.IGNORE_CASE).matchEntire(it) }
        if (match != null) {
            val minor = match.groupValues[2].equals("minor",true)
            val names = if (minor) listOf("Ab","Eb","Bb","F","C","G","D","A","E","B","F#","C#","G#","D#","A#")
                else listOf("Cb","Gb","Db","Ab","Eb","Bb","F","C","G","D","A","E","B","F#","C#")
            val input = match.groupValues[1]
            val pitchClass = mapOf("C" to 0,"D" to 2,"E" to 4,"F" to 5,"G" to 7,"A" to 9,"B" to 11)
            fun pitch(name: String): Int {
                val base = pitchClass.getValue(name.take(1).uppercase(java.util.Locale.ROOT))
                return Math.floorMod(base + when(name.getOrNull(1)) { '#' -> 1; 'b','B' -> -1; else -> 0 },12)
            }
            val exact = names.indexOfFirst { it.equals(input,true) }
            val index = if (exact >= 0) exact else names.indices.filter { pitch(names[it])==pitch(input) }
                .minByOrNull { kotlin.math.abs(it-7) } ?: -1
            if (index >= 0) event(0,0,0xff,0x59,2,index-7,if(minor) 1 else 0)
        }
        val channels = (0..15).filter { it != 9 }
        val ends = LongArray(16)
        // Channel 0 is reserved for overflow notes without bends.
        for(c in channels) {
            event(0,0,0xb0+c,101,0); event(0,0,0xb0+c,100,0)
            event(0,0,0xb0+c,6,2); event(0,0,0xb0+c,38,0)
            event(0,0,0xb0+c,101,127); event(0,0,0xb0+c,100,127)
        }
        for(n in notes.sortedBy{it.start}) {
            require(n.start.isFinite() && n.end.isFinite() && n.start>=0 && n.end>n.start && n.pitch in 0..127 && n.velocity in 1..127)
            val start=tick(n.start)
            val end=maxOf(start+1,tick(n.end))
            val channel=channels.firstOrNull{it!=0 && ends[it]<=start} ?: 0
            ends[channel]=maxOf(ends[channel],end)
            fun bend(t:Long,cents:Int,order:Int) {
                val value=(8192+cents.coerceIn(-200,200)*8192/200).coerceIn(0,16383)
                event(t,order,0xe0+channel,value and 127,value shr 7)
            }
            if(channel!=0) {
                bend(start,0,2)
                var previous=0
                for((i,cents) in n.bends.withIndex()) {
                    val t=tick(n.start+i*BasicPitchEngine.HOP.toDouble()/BasicPitchEngine.RATE)
                    if(t>=end) break
                    if(cents!=previous){bend(t,cents,3);previous=cents}
                }
                bend(end,0,1)
            }
            event(start,4,0x90+channel,n.pitch,n.velocity)
            event(end,0,0x80+channel,n.pitch,0)
        }
        val track=ByteArrayOutputStream()
        fun delta(value:Long) {
            require(value in 0..0x0fffffffL)
            var v=value
            val bytes=mutableListOf((v and 127).toInt())
            v=v shr 7
            while(v>0){bytes.add(((v and 127) or 128).toInt());v=v shr 7}
            for(b in bytes.asReversed()) track.write(b)
        }
        var previous=0L
        for(e in events.sortedWith(compareBy<Event>{it.tick}.thenBy{it.order})) {
            delta(e.tick-previous);track.write(e.bytes);previous=e.tick
        }
        delta(0);track.write(byteArrayOf(0xff.toByte(),0x2f,0))
        require(!output.exists())
        val temp=File.createTempFile("midi-", ".part",output.absoluteFile.parentFile)
        try {
            DataOutputStream(temp.outputStream().buffered()).use { out ->
                out.writeBytes("MThd");out.writeInt(6);out.writeShort(0);out.writeShort(1);out.writeShort(ppq)
                out.writeBytes("MTrk");out.writeInt(track.size());track.writeTo(out)
            }
            check(temp.renameTo(output))
        } finally { temp.delete() }
    }
}
