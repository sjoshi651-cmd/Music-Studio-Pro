package com.musicstudiopro.replacement

import java.io.DataInputStream
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.math.sqrt

/** Match an already rendered SF2 or SFZ replacement to its aligned original.
 * Uniform pre-fader trim only: no resampling, timing, sample edits or per-hit
 * normalization. The floating-point mixer subsequently reserves headroom for
 * the entire fader range, including this trim. Original files stay immutable.
 */
object ReplacementLevelMatch {
    private const val MIN_TRIM=0.125f
    private const val MAX_TRIM=32f

    fun trimWav(original:File,rendered:File,frames:Long,cancelled:()->Boolean={false}):Float {
        require(AlignedWav.valid(original,44100,frames)&&AlignedWav.valid(rendered,44100,frames))
        return match(rms(original,frames,44,cancelled),rms(rendered,frames,44,cancelled))
    }

    fun trimPcm(original:File,rendered:File,frames:Long,cancelled:()->Boolean={false}):Float {
        require(AlignedWav.valid(original,44100,frames)&&rendered.isFile&&rendered.length()==frames*4)
        return match(rms(original,frames,44,cancelled),rms(rendered,frames,0,cancelled))
    }

    private fun match(dry:Double,wet:Double):Float {
        // No invented audio or amplification of digital silence. A MIDI track
        // with zero notes can legitimately render silence.
        if(dry==0.0||wet==0.0)return 1f
        return (dry/wet).toFloat().coerceIn(MIN_TRIM,MAX_TRIM)
    }

    private fun rms(file:File,frames:Long,headerBytes:Int,cancelled:()->Boolean):Double {
        var squares=0.0
        DataInputStream(file.inputStream().buffered(65536)).use { input ->
            if(headerBytes>0)input.readFully(ByteArray(headerBytes))
            val data=ByteArray(65536)
            var remaining=frames*4
            while(remaining>0){
                if(cancelled())throw CancellationException("Level matching cancelled")
                val count=minOf(remaining,data.size.toLong()).toInt()
                input.readFully(data,0,count)
                var i=0
                while(i<count){
                    val sample=((data[i].toInt() and 255) or (data[i+1].toInt() shl 8)).toShort().toDouble()
                    squares+=sample*sample
                    i+=2
                }
                remaining-=count
            }
        }
        return sqrt(squares/(frames*2.0))
    }
}
