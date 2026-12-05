package com.musicstudiopro.replacement

import android.content.Context
import com.musicstudiopro.FluidSynthEngine
import com.musicstudiopro.soundpacks.SoundFontPresets
import com.musicstudiopro.soundpacks.SoundPackManager
import java.io.File
import java.io.RandomAccessFile

/** Reuses the existing preset reader and native synthesizer. Never modifies source stems. */
class InstrumentSynthesis(private val context: Context) {
    data class Choice(val soundFont: File, val preset: SoundFontPresets.Preset)
    fun soundFonts(): List<File> {
        val bundled = context.assets.list("soundfonts").orEmpty().filter { it.endsWith(".sf2",true) }.map { name ->
            val dir = File(context.filesDir,"bundled-soundfonts")
            check(dir.isDirectory || dir.mkdirs())
            val file = File(dir,name)
            if (!file.isFile) {
                val tmp = File.createTempFile("soundfont-", ".part",dir)
                try {
                    context.assets.open("soundfonts/$name").use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    require(tmp.length() in 12L..838860800L)
                    require(SoundFontPresets.read(tmp).isNotEmpty())
                    check(tmp.renameTo(file))
                } finally { tmp.delete() }
            }
            file
        }
        return (bundled + SoundPackManager(context).installed()).filter { it.isFile &&
            it.name.endsWith(".sf2",true) }.distinctBy { it.canonicalPath }
    }
    fun presets(file: File): List<SoundFontPresets.Preset> =
        SoundFontPresets.read(file).filter { it.bank != 128 }
    @Synchronized
    fun render(choice: Choice, midi: File, output: File, frames: Long,
               cancelled: () -> Boolean = { false }): File {
        require(frames in 1..(Long.MAX_VALUE/4-441000))
        require(choice.preset in presets(choice.soundFont))
        require(!output.exists())
        val parent = requireNotNull(output.absoluteFile.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        check(parent.usableSpace >= frames*4 + 441000L*4)
        val tmp = File.createTempFile("replacement-", ".pcm",parent)
        try {
            if(cancelled()) throw java.util.concurrent.CancellationException()
            FluidSynthEngine().render(choice.soundFont,midi,tmp,44100,frames+441000,
                choice.preset.bank,choice.preset.program,cancelled)
            if(cancelled()) throw java.util.concurrent.CancellationException()
            // Pad short renders with silence; trim tails beyond original song duration.
            RandomAccessFile(tmp,"rw").use { it.setLength(frames*4); it.fd.sync() }
            check(tmp.renameTo(output))
            return output
        } finally { tmp.delete() }
    }
}
