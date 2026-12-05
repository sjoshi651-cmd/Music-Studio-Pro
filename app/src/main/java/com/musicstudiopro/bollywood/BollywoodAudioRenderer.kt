package com.musicstudiopro.bollywood

import com.musicstudiopro.FluidSynthEngine
import com.musicstudiopro.replacement.ExportWavValidation
import com.musicstudiopro.soundpacks.SoundFontPresets
import java.io.*
import java.util.concurrent.CancellationException
import kotlin.math.*

/** Worker-thread renderer. Caller supplies the intended MIDI trigger note and cycle duration. */
class BollywoodAudioRenderer {
    data class Sound(val layer: BollywoodLayerSession.Layer, val note: Int,
                     val cycleMs: Long, val sourceBpm: Double? = null, val velocity: Int = 100)

    private fun checkCancel(cancelled: () -> Boolean) {
        if (cancelled()) throw CancellationException()
    }

    private fun midi(sound: Sound, file: File) {
        val note = sound.note + sound.layer.transpose
        require(note in 0..127 && sound.velocity in 1..127)
        require(sound.cycleMs in 40..120000)
        val channel = if (sound.layer.bank == 128) 9 else 0
        val track = ByteArrayOutputStream()
        track.write(byteArrayOf(0, 0xff.toByte(), 0x51, 3, 7, 0xa1.toByte(), 0x20))
        track.write(0); track.write(0x90 or channel); track.write(note); track.write(sound.velocity)
        var ticks = (sound.cycleMs * 960 / 1000).toInt()
        val delta = mutableListOf(ticks and 127)
        ticks = ticks ushr 7
        while (ticks > 0) { delta.add((ticks and 127) or 128); ticks = ticks ushr 7 }
        delta.asReversed().forEach { track.write(it) }
        track.write(0x80 or channel); track.write(note); track.write(0)
        track.write(byteArrayOf(0, 0xff.toByte(), 0x2f, 0))
        DataOutputStream(file.outputStream()).use {
            it.writeBytes("MThd"); it.writeInt(6); it.writeShort(0); it.writeShort(1); it.writeShort(480)
            it.writeBytes("MTrk"); it.writeInt(track.size()); track.writeTo(it)
        }
    }

    fun render(base: File, soundFont: File, sounds: List<Sound>, output: File,
               cancelled: () -> Boolean = { false }): File {
        ExportWavValidation.validate(base)
        require(!output.exists() && output.canonicalFile != base.canonicalFile &&
            output.canonicalFile != soundFont.canonicalFile)
        val parent = requireNotNull(output.absoluteFile.parentFile)
        require(parent.isDirectory || parent.mkdirs())
        val frames = (base.length()-44)/4
        require(sounds.map { it.layer.id }.distinct().size == sounds.size)
        if (sounds.isNotEmpty()) require(BollywoodSoundCatalog.verified(soundFont, cancelled))
        val presets = if (sounds.isEmpty()) emptyList() else SoundFontPresets.read(soundFont)
        val work = File(parent, "bollywood-"+java.util.UUID.randomUUID())
        check(work.mkdirs())
        val tmp = File(work,"mix.wav")
        try {
            // Accumulate in a disk-backed float mix, one layer at a time.
            val acc = File(work,"mix.f32")
            require(parent.usableSpace >= frames*12 + 64L*1024*1024) { "Insufficient mixing storage" }
            RandomAccessFile(acc,"rw").use { mix ->
                RandomAccessFile(base,"r").use { input ->
                    input.seek(44)
                    repeatBlocks(frames,cancelled) { _, n ->
                        repeat(n*2) { mix.writeFloat(java.lang.Short.reverseBytes(input.readShort()).toFloat()/32768f) }
                    }
                }
                for ((index,sound) in sounds.withIndex()) {
                    checkCancel(cancelled)
                    val layer = sound.layer
                    require(layer.volume in 0.0..2.0 && layer.pan in -1.0..1.0 && layer.transpose in -24..24)
                    require(presets.any { it.bank == layer.bank && it.program == layer.program })
                    val mid = File(work,"note.mid")
                    val raw = File(work,"note.pcm")
                    midi(sound,mid)
                    val cycle = (sound.cycleMs*44100/1000).toInt()
                    FluidSynthEngine().render(soundFont,mid,raw,44100,cycle.toLong(),layer.bank,layer.program,cancelled)
                    val samples = FloatArray(cycle*2)
                    DataInputStream(raw.inputStream().buffered()).use { input ->
                        val count = minOf(samples.size.toLong(),raw.length()/2).toInt()
                        for (i in 0 until count) {
                            if (i % 8192 == 0) checkCancel(cancelled)
                            samples[i] = java.lang.Short.reverseBytes(input.readShort()).toFloat()/32768f
                        }
                    }
                    mid.delete(); raw.delete()
                    val loop = BollywoodLoopEngine.prepare(samples,layer,frames,sound.sourceBpm,cancelled)
                    val left = (layer.volume * (1.0-maxOf(0.0,layer.pan))).toFloat()
                    val right = (layer.volume * (1.0+minOf(0.0,layer.pan))).toFloat()
                    var pos = loop.startFrame
                    while (pos < loop.audibleEndFrame) {
                        checkCancel(cancelled)
                        val n = minOf(4096L,loop.audibleEndFrame-pos).toInt()
                        val block = FloatArray(n*2)
                        loop.read(pos,block,cancelled)
                        mix.seek(pos*8)
                        for (i in block.indices) block[i] = mix.readFloat() + block[i]*(if(i%2==0) left else right)
                        mix.seek(pos*8)
                        block.forEach { mix.writeFloat(it) }
                        pos += n
                    }
                }
                // Global peak protection avoids hard clipping; unchanged mix stays at unity.
                var peak = 1f
                mix.seek(0)
                repeatBlocks(frames,cancelled) { _, n -> repeat(n*2) { peak = maxOf(peak,abs(mix.readFloat())) } }
                mix.seek(0)
                DataOutputStream(tmp.outputStream().buffered()).use { out ->
                    val header = ByteArray(44)
                    DataInputStream(base.inputStream()).use { it.readFully(header) }
                    out.write(header)
                    repeatBlocks(frames,cancelled) { _, n ->
                        repeat(n*2) {
                            val value = (mix.readFloat()/peak*32768f).roundToInt().coerceIn(-32768,32767)
                            out.writeShort(java.lang.Short.reverseBytes(value.toShort()).toInt())
                        }
                    }
                }
            }
            checkCancel(cancelled)
            ExportWavValidation.validate(tmp)
            check(tmp.length()==base.length())
            check(!output.exists() && tmp.renameTo(output))
            return output
        } finally { work.deleteRecursively() }
    }

    private fun repeatBlocks(frames: Long, cancelled: () -> Boolean, block: (Long,Int) -> Unit) {
        var pos = 0L
        while (pos < frames) {
            checkCancel(cancelled)
            val n = minOf(4096L,frames-pos).toInt()
            block(pos,n); pos += n
        }
    }
}
