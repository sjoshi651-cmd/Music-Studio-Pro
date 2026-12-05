package com.musicstudiopro.replacement

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.roundToLong

/** Writes explicit rhythm events, not melodic pitch estimates. */
object PercussionMidiWriter {
    data class Hit(val seconds: Double, val note: Int, val velocity: Int)
    private data class Event(val tick: Long, val on: Boolean, val hit: Hit)
    fun write(hits: List<Hit>, output: File) {
        require(hits.isNotEmpty())
        require(!output.exists())
        val events = hits.flatMap { hit ->
            require(hit.seconds.isFinite() && hit.seconds in 0.0..36000.0)
            require(hit.note in 0..127 && hit.velocity in 1..127)
            val tick = (hit.seconds * 960).roundToLong()
            listOf(Event(tick, true, hit), Event(tick + 48, false, hit))
        }.sortedWith(compareBy<Event> { it.tick }.thenBy { it.on })
        val track = ByteArrayOutputStream()
        fun delta(value: Long) {
            require(value in 0..0x0fffffffL)
            var v = value
            val bytes = mutableListOf((v and 127).toInt())
            v = v shr 7
            while (v > 0) { bytes.add(((v and 127) or 128).toInt()); v = v shr 7 }
            bytes.asReversed().forEach { track.write(it) }
        }
        // 480 PPQ, 120 BPM: 960 ticks per second.
        track.write(byteArrayOf(0, 0xff.toByte(), 0x51, 3, 7, 0xa1.toByte(), 0x20))
        var previous = 0L
        for (event in events) {
            delta(event.tick - previous)
            track.write(if (event.on) 0x99 else 0x89)
            track.write(event.hit.note)
            track.write(if (event.on) event.hit.velocity else 0)
            previous = event.tick
        }
        track.write(byteArrayOf(0, 0xff.toByte(), 0x2f, 0))
        val parent = requireNotNull(output.absoluteFile.parentFile)
        require(parent.isDirectory || parent.mkdirs())
        val temp = File.createTempFile("drum-midi-", ".part", parent)
        try {
            DataOutputStream(temp.outputStream().buffered()).use { out ->
                out.writeBytes("MThd"); out.writeInt(6); out.writeShort(0)
                out.writeShort(1); out.writeShort(480)
                out.writeBytes("MTrk"); out.writeInt(track.size()); track.writeTo(out)
            }
            check(temp.renameTo(output))
        } finally { temp.delete() }
    }
}
