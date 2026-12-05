package com.musicstudiopro.replacement

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.*

/** Energy-based onset baseline for isolated percussion, not a drum classifier. */
object PercussionOnsetDetector {
    fun detect(file: File, note: Int, cancelled: () -> Boolean = { false }): List<PercussionMidiWriter.Hit> {
        require(note in 0..127)
        return RandomAccessFile(file, "r").use { f ->
            fun tag() = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
            fun u32() = Integer.reverseBytes(f.readInt()).toLong() and 0xffffffffL
            fun u16() = java.lang.Short.reverseBytes(f.readShort()).toInt() and 65535
            require(tag() == "RIFF" && u32() == f.length()-8 && tag() == "WAVE")
            require(tag() == "fmt " && u32() == 16L && u16() == 1 && u16() == 2)
            require(u32() == 44100L && u32() == 176400L && u16() == 4 && u16() == 16)
            require(tag() == "data")
            val bytes = u32()
            require(bytes % 4 == 0L && bytes == f.length()-44)
            val buffer = ByteArray(441 * 4)
            val hits = mutableListOf<PercussionMidiWriter.Hit>()
            var frame = 0L
            var floor = 0.001
            var previous = 0.0
            var last = -100000L
            while (frame < bytes/4) {
                if (cancelled()) throw java.util.concurrent.CancellationException()
                val count = minOf(441L, bytes/4-frame).toInt()
                f.readFully(buffer, 0, count*4)
                var energy = 0.0
                for (i in 0 until count*4 step 2) {
                    val sample = ((buffer[i].toInt() and 255) or (buffer[i+1].toInt() shl 8)).toShort().toDouble()/32768.0
                    energy += sample*sample
                }
                val rms = sqrt(energy/(count*2))
                if (rms > maxOf(0.008, floor*3.0, previous*1.5) && frame-last >= 2205) {
                    val velocity = (127*sqrt(rms)).roundToInt().coerceIn(1,127)
                    hits.add(PercussionMidiWriter.Hit(frame/44100.0, note, velocity))
                    last = frame
                }
                floor = 0.98*floor + 0.02*rms
                previous = rms
                frame += count
            }
            hits
        }
    }
}
