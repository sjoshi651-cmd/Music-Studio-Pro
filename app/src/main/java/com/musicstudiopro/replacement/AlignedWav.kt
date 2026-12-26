package com.musicstudiopro.replacement

import java.io.File
import java.io.RandomAccessFile

/** Strict validation for the canonical PCM WAVs produced by this app, not arbitrary imported WAVs. */
object AlignedWav {
    const val MAX_FRAMES = 1073741814L

    fun frames(file: File, rate: Int = 44100): Long {
        require(rate in 8000..96000 && file.isFile && file.length() >= 48)
        RandomAccessFile(file,"r").use { f ->
            fun tag() = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
            fun u32() = Integer.reverseBytes(f.readInt()).toLong() and 0xffffffffL
            fun u16() = java.lang.Short.reverseBytes(f.readShort()).toInt() and 0xffff
            require(tag()=="RIFF" && u32()==file.length()-8 && tag()=="WAVE")
            require(tag()=="fmt " && u32()==16L && u16()==1 && u16()==2)
            require(u32()==rate.toLong() && u32()==rate*4L && u16()==4 && u16()==16)
            require(tag()=="data")
            val bytes=u32()
            require(bytes==file.length()-44 && bytes%4==0L && bytes/4 in 1..MAX_FRAMES)
            return bytes/4
        }
    }

    /** Distinguish a valid audible render from a silent WAV independently of
     * the onset detector. The native sampler has already checked actual keys. */
    fun hasSignal(file:File,expectedFrames:Long,cancelled:()->Boolean={false}):Boolean {
        if(!valid(file,44100,expectedFrames))return false
        java.io.DataInputStream(file.inputStream().buffered(65536)).use{input->
            input.readFully(ByteArray(44));val data=ByteArray(65536)
            var remaining=expectedFrames*4
            while(remaining>0){
                if(cancelled())throw java.util.concurrent.CancellationException()
                val n=minOf(remaining,data.size.toLong()).toInt();input.readFully(data,0,n)
                for(i in 0 until n step 2){
                    val value=((data[i].toInt() and 255) or (data[i+1].toInt() shl 8)).toShort().toInt()
                    if(kotlin.math.abs(value)>2)return true
                }
                remaining-=n
            }
        }
        return false
    }

    fun valid(file: File, rate: Int, expectedFrames: Long): Boolean =
        runCatching { frames(file,rate)==expectedFrames }.getOrDefault(false)
}
