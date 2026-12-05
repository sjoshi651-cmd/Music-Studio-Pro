package com.musicstudiopro

import java.io.File
import java.io.RandomAccessFile

/** Validates the format-zero MIDI emitted by MidiWriter, including event boundaries. */
object MidiCacheValidation {
    fun complete(file: File): Boolean = runCatching {
        RandomAccessFile(file,"r").use { f ->
            require(f.readInt()==0x4d546864 && f.readInt()==6)
            require(f.readUnsignedShort()==0 && f.readUnsignedShort()==1)
            require(f.readUnsignedShort() in 1..32767)
            require(f.readInt()==0x4d54726b)
            val size=f.readInt()
            require(size>=4 && f.filePointer+size==f.length())
            fun vlq(): Int {
                var value=0
                repeat(4) {
                    val b=f.readUnsignedByte()
                    value=(value shl 7) or (b and 127)
                    if (b<128) return value
                }
                error("Invalid MIDI VLQ")
            }
            var ended=false
            while(f.filePointer<f.length()) {
                vlq()
                val status=f.readUnsignedByte()
                when {
                    status==255 -> {
                        val type=f.readUnsignedByte()
                        val length=vlq()
                        require(length.toLong()<=f.length()-f.filePointer)
                        if(type==47) {
                            require(length==0 && f.filePointer==f.length())
                            ended=true
                        } else f.seek(f.filePointer+length)
                    }
                    status in 128..239 -> {
                        val count=if(status shr 4 in 12..13) 1 else 2
                        repeat(count) { require(f.readUnsignedByte()<128) }
                    }
                    else -> error("Unexpected MIDI event")
                }
            }
            require(ended)
        }
        true
    }.getOrDefault(false)
}
