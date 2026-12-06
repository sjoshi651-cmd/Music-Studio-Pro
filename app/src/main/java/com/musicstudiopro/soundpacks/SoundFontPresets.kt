package com.musicstudiopro.soundpacks
import java.io.File
import java.io.RandomAccessFile

object SoundFontPresets {
    data class Preset(val name: String, val bank: Int, val program: Int)
    /** Standard replacement must not select the dedicated Indian sound bank.
     * Inspect the original name marker and bounded SF2 INFO fields (including INAM),
     * so legacy UUID imports with identifying metadata are also excluded.
     */
    fun isReservedName(name: String): Boolean =
        name.lowercase(java.util.Locale.ROOT).filter { it.isLetterOrDigit() }.contains("sscanindia")

    fun allowedForStandardReplacement(file: File): Boolean {
        if (isReservedName(file.name)) return false
        return runCatching {
            RandomAccessFile(file, "r").use { f ->
                fun tag() = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
                fun u32() = Integer.reverseBytes(f.readInt()).toLong() and 0xffffffffL
                require(tag() == "RIFF")
                val end = 8L + u32()
                require(end in 12L..f.length() && tag() == "sfbk")
                while (f.filePointer + 8 <= end) {
                    val type = tag()
                    val size = u32()
                    val stop = f.filePointer + size
                    require(stop + (size and 1L) <= end)
                    if (type == "LIST" && size >= 4 && tag() == "INFO") {
                        while (f.filePointer + 8 <= stop) {
                            val field = tag()
                            val bytes = u32()
                            val pos = f.filePointer
                            require(pos + bytes + (bytes and 1L) <= stop)
                            if (field in setOf("INAM", "ICMT", "IPRD", "IENG")) {
                                require(bytes <= 65536)
                                val value = ByteArray(bytes.toInt()).also { f.readFully(it) }
                                    .toString(Charsets.ISO_8859_1)
                                if (isReservedName(value)) return@use false
                            }
                            f.seek(pos + bytes + (bytes and 1L))
                        }
                    }
                    f.seek(stop + (size and 1L))
                }
                true
            }
        }.getOrDefault(false)
    }
    fun read(file: File): List<Preset> = RandomAccessFile(file, "r").use { f ->
        fun tag() = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
        fun u16() = f.readUnsignedByte() or (f.readUnsignedByte() shl 8)
        fun u32() = u16().toLong() or (u16().toLong() shl 16)
        require(tag() == "RIFF")
        val end = 8L + u32()
        require(end in 12L..f.length() && tag() == "sfbk")
        while (f.filePointer + 8 <= end) {
            val type = tag()
            val size = u32()
            val stop = f.filePointer + size
            require(stop <= end)
            if (type == "LIST" && size >= 4 && tag() == "pdta") {
                while (f.filePointer + 8 <= stop) {
                    val sub = tag()
                    val bytes = u32()
                    val pos = f.filePointer
                    require(pos + bytes <= stop)
                    if (sub == "phdr") {
                        require(bytes >= 38 && bytes % 38 == 0L && bytes / 38 <= 65536)
                        val result = ArrayList<Preset>()
                        repeat((bytes / 38).toInt()) { index ->
                            val name = ByteArray(20).also { f.readFully(it) }
                                .toString(Charsets.ISO_8859_1).substringBefore('\u0000').trim()
                            val program = u16()
                            val bank = u16()
                            f.skipBytes(14)
                            if (index < bytes / 38 - 1) {
                                require(program in 0..127 && bank in 0..16383)
                                result.add(Preset(name, bank, program))
                            } else require(name == "EOP")
                        }
                        return@use result.toList()
                    }
                    require(pos + bytes + (bytes and 1L) <= stop)
                    f.seek(pos + bytes + (bytes and 1L))
                }
            }
            require(stop + (size and 1L) <= end)
            f.seek(stop + (size and 1L))
        }
        error("SoundFont preset headers not found")
    }
}
