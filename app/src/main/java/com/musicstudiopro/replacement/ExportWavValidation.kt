package com.musicstudiopro.replacement
import java.io.File
import java.io.RandomAccessFile
object ExportWavValidation {
    fun validate(file: File) {
        require(file.isFile && file.length() > 44 && (file.length()-44)%4==0L) { "Invalid WAV length" }
        RandomAccessFile(file,"r").use { f ->
            fun tag() = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
            fun u32() = Integer.reverseBytes(f.readInt()).toLong() and 0xffffffffL
            fun u16() = java.lang.Short.reverseBytes(f.readShort()).toInt() and 0xffff
            require(tag()=="RIFF" && u32()==f.length()-8 && tag()=="WAVE")
            require(tag()=="fmt " && u32()==16L && u16()==1 && u16()==2)
            require(u32()==44100L && u32()==176400L && u16()==4 && u16()==16)
            require(tag()=="data" && u32()==f.length()-44)
        }
    }
}
