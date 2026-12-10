package com.musicstudiopro.replacement

import android.content.Context
import com.musicstudiopro.FluidSynthEngine
import com.musicstudiopro.soundpacks.SoundFontPresets
import com.musicstudiopro.soundpacks.SoundPackManager
import com.musicstudiopro.soundpacks.ReservedSoundFonts
import java.io.File
import java.io.RandomAccessFile

/** Reuses the existing preset reader and native synthesizer. Never modifies source stems. */
class InstrumentSynthesis(private val context: Context) {
    data class Choice(val soundFont: File, val preset: SoundFontPresets.Preset)
    fun soundFonts(cancelled: () -> Boolean = { false }): List<File> {
        val bundled = context.assets.list("soundfonts").orEmpty().filter { it.endsWith(".sf2",true) && !SoundFontPresets.isReservedName(it) }.map { name ->
            if (cancelled()) throw java.util.concurrent.CancellationException()
            val dir = File(context.filesDir,"bundled-soundfonts")
            check(dir.isDirectory || dir.mkdirs())
            val file = File(dir,name)
            if (!file.isFile) {
                val tmp = File.createTempFile("soundfont-", ".part",dir)
                try {
                    context.assets.open("soundfonts/$name").use { input ->
                        tmp.outputStream().buffered().use { out ->
                            val buffer = ByteArray(65536)
                            var bytes = 0L
                            while (true) {
                                if (cancelled()) throw java.util.concurrent.CancellationException()
                                val n = input.read(buffer)
                                if (n < 0) break
                                bytes += n
                                require(bytes <= SoundPackManager.MAX_BYTES) { "Bundled SoundFont is too large" }
                                require(dir.usableSpace >= n.toLong()) { "Insufficient storage for SoundFont" }
                                out.write(buffer,0,n)
                            }
                        }
                    }
                    require(tmp.length() in 12L..SoundPackManager.MAX_BYTES)
                    require(SoundFontPresets.read(tmp).isNotEmpty())
                    if (cancelled()) throw java.util.concurrent.CancellationException()
                    check(tmp.renameTo(file))
                } finally { tmp.delete() }
            }
            file
        }
        val installed = SoundPackManager(context).installed()
        val reserved = ReservedSoundFonts(context)
        for (file in installed.filter { SoundFontPresets.isReservedName(it.name) }) {
            reserved.rememberNamed(file.name,reserved.digest(file,cancelled))
        }
        return (bundled + installed).filter { it.isFile &&
            it.name.endsWith(".sf2",true) && reserved.allows(it,cancelled) }.distinctBy { it.canonicalPath }
    }
    fun presets(file: File): List<SoundFontPresets.Preset> =
        if (ReservedSoundFonts(context).allows(file)) SoundFontPresets.read(file).filter { it.bank != 128 } else emptyList()
    @Synchronized
    fun render(choice: Choice, midi: File, output: File, frames: Long,
               cancelled: () -> Boolean = { false }): File {
        require(frames in 1..(Long.MAX_VALUE/8-441000))
        require(ReservedSoundFonts(context).allows(choice.soundFont,cancelled)) { "SoundFont unavailable for standard replacement" }
        require(choice.preset in presets(choice.soundFont))
        require(!output.exists())
        val parent = requireNotNull(output.absoluteFile.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        check(parent.usableSpace >= (frames+441000L)*4 + 16L*1024*1024) { "Insufficient storage for replacement synthesis" }
        val tmp = File.createTempFile("replacement-", ".pcm",parent)
        try {
            if(cancelled()) throw java.util.concurrent.CancellationException()
            FluidSynthEngine().render(choice.soundFont,midi,tmp,44100,frames+441000,
                choice.preset.bank,choice.preset.program,cancelled)
            if(cancelled()) throw java.util.concurrent.CancellationException()
            // Pad short renders with silence; trim tails beyond original song duration.
            RandomAccessFile(tmp,"rw").use { pcm ->
                require(pcm.length()%4==0L)
                val target=frames*4
                if(pcm.length()>target) pcm.setLength(target)
                else if(pcm.length()<target) {
                    pcm.seek(pcm.length())
                    val silence=ByteArray(65536)
                    while(pcm.filePointer<target) {
                        if(cancelled()) throw java.util.concurrent.CancellationException()
                        pcm.write(silence,0,minOf(silence.size.toLong(),target-pcm.filePointer).toInt())
                    }
                }
                pcm.fd.sync()
                check(pcm.length()==target)
            }
            if(cancelled()) throw java.util.concurrent.CancellationException()
            check(tmp.renameTo(output))
            return output
        } finally { tmp.delete() }
    }
}
