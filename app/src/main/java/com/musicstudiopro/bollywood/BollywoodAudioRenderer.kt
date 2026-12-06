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
        checkCancel(cancelled)
        ExportWavValidation.validate(base)
        require(!output.exists() && output.canonicalFile != base.canonicalFile &&
            output.canonicalFile != soundFont.canonicalFile)
        val parent = requireNotNull(output.absoluteFile.parentFile)
        require(parent.isDirectory || parent.mkdirs())
        val baseLength = base.length()
        val baseModified = base.lastModified()
        val fontLength = soundFont.length()
        val fontModified = soundFont.lastModified()
        val frames = (baseLength-44)/4
        require(sounds.map { it.layer.id }.distinct().size == sounds.size)
        val validation = BollywoodLayerSession((frames*1000/44100).coerceAtLeast(1))
        validation.restore(BollywoodLayerSession.History(sounds.map { it.layer.copy(note=it.note,cycleMs=it.cycleMs,sourceBpm=it.sourceBpm,velocity=it.velocity) },emptyList(),emptyList()))
        if (sounds.isNotEmpty()) require(BollywoodSoundCatalog.verified(soundFont, cancelled)) { "Verified SSCANINDIA SoundFont is missing or invalid" }
        checkCancel(cancelled)
        val presets = if (sounds.isEmpty()) emptyList() else SoundFontPresets.read(soundFont)
        val work = File(parent, "bollywood-"+java.util.UUID.randomUUID())
        check(work.mkdirs())
        val tmp = File(work,"mix.wav")
        try {
            val bytes = ByteArray(4096*8)
            val pcmBytes = ByteArray(4096*4)
            val buffer = java.nio.ByteBuffer.wrap(bytes)
            val pcm = java.nio.ByteBuffer.wrap(pcmBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val block = FloatArray(4096*2)
            // Accumulate in a disk-backed float mix, one layer at a time.
            val acc = File(work,"mix.f32")
            require(parent.usableSpace >= frames*12 + 64L*1024*1024) { "Insufficient mixing storage" }
            RandomAccessFile(acc,"rw").use { mix ->
                RandomAccessFile(base,"r").use { input ->
                    input.seek(44)
                    repeatBlocks(frames,cancelled) { _, n ->
                        input.readFully(pcmBytes,0,n*4)
                        pcm.clear(); buffer.clear()
                        repeat(n*2) { buffer.putFloat(pcm.getShort().toFloat()/32768f) }
                        mix.write(bytes,0,n*8)
                    }
                }
                for (sound in sounds) {
                    checkCancel(cancelled)
                    val layer = sound.layer
                    require(soundFont.length()==fontLength && soundFont.lastModified()==fontModified) { "SoundFont changed during rendering" }
                    require(layer.volume in 0.0..2.0 && layer.pan in -1.0..1.0 && layer.transpose in -24..24)
                    require(presets.any { it.bank == layer.bank && it.program == layer.program }) { "Selected Bollywood preset is unavailable" }
                    val mid = File(work,"note.mid")
                    val raw = File(work,"note.pcm")
                    require(sound.cycleMs in 40..120000)
                    val cycle = (sound.cycleMs*44100/1000).toInt()
                    val streaming = layer.targetBpm != null && layer.targetBpm != sound.sourceBpm
                    val target = if (streaming) BollywoodTempoSync.targetFrames(cycle,requireNotNull(sound.sourceBpm),requireNotNull(layer.targetBpm)) else cycle
                    if (streaming) require(cycle >= 1764)
                    val tempoBytes = if (streaming) target*8L else 0L
                    require(parent.usableSpace >= cycle*4L + tempoBytes + frames*4L + 16L*1024*1024) { "Insufficient loop processing storage" }
                    val runtime = Runtime.getRuntime()
                    val available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
                    require(available >= 16L*1024*1024) { "Insufficient Java heap for sound processing" }
                    midi(sound,mid)
                    FluidSynthEngine().render(soundFont,mid,raw,44100,cycle.toLong(),layer.bank,layer.program,cancelled)
                    checkCancel(cancelled)
                    val tempo = File(work,"tempo.f32")
                    val loop = if (streaming) {
                        val count = BollywoodTempoSync.stretchFile(raw,tempo,cycle,requireNotNull(sound.sourceBpm),requireNotNull(layer.targetBpm),cancelled)
                        BollywoodLoopEngine.prepareDisk(tempo,count,layer,frames)
                    } else {
                        BollywoodLoopEngine.prepareDisk(raw,cycle,layer,frames,rawPcm16 = true)
                    }
                    loop.use {
                    mid.delete()
                    val left = (layer.volume * (1.0-maxOf(0.0,layer.pan))).toFloat()
                    val right = (layer.volume * (1.0+minOf(0.0,layer.pan))).toFloat()
                    var pos = loop.startFrame
                    while (pos < loop.audibleEndFrame) {
                        checkCancel(cancelled)
                        val n = minOf(4096L,loop.audibleEndFrame-pos).toInt()
                        loop.read(pos,block,cancelled)
                        mix.seek(pos*8)
                        mix.readFully(bytes,0,n*8)
                        for (i in 0 until n*2) {
                            val value = buffer.getFloat(i*4) + block[i]*(if(i%2==0) left else right)
                            buffer.putFloat(i*4,value)
                        }
                        mix.seek(pos*8)
                        mix.write(bytes,0,n*8)
                        pos += n
                    }
                    }
                    check(raw.delete()) { "Cannot release temporary PCM" }
                    if (tempo.exists()) check(tempo.delete()) { "Cannot release temporary tempo PCM" }
                }
                // Global peak protection avoids hard clipping; unchanged mix stays at unity.
                var peak = 1f
                mix.seek(0)
                repeatBlocks(frames,cancelled) { _, n ->
                    mix.readFully(bytes,0,n*8)
                    buffer.clear()
                    repeat(n*2) { peak = maxOf(peak,abs(buffer.getFloat())) }
                }
                mix.seek(0)
                DataOutputStream(tmp.outputStream().buffered()).use { out ->
                    val header = ByteArray(44)
                    DataInputStream(base.inputStream()).use { it.readFully(header) }
                    out.write(header)
                    repeatBlocks(frames,cancelled) { _, n ->
                        mix.readFully(bytes,0,n*8)
                        buffer.clear(); pcm.clear()
                        repeat(n*2) {
                            val value = (buffer.getFloat()/peak*32768f).roundToInt().coerceIn(-32768,32767)
                            pcm.putShort(value.toShort())
                        }
                        out.write(pcmBytes,0,n*4)
                    }
                }
            }
            checkCancel(cancelled)
            ExportWavValidation.validate(tmp)
            check(base.length()==baseLength && base.lastModified()==baseModified) { "Replacement audio changed during rendering" }
            if(sounds.isNotEmpty()) check(soundFont.length()==fontLength && soundFont.lastModified()==fontModified) { "SoundFont changed during rendering" }
            check(tmp.length()==baseLength) { "Rendered WAV duration differs from replacement" }
            checkCancel(cancelled)
            check(!output.exists() && tmp.renameTo(output)) { "Cannot publish completed Bollywood preview" }
            return output
        } catch (e: OutOfMemoryError) {
            throw IOException("Not enough memory to render sound. Shorten the loop or close other apps.", e)
        } finally { work.deleteRecursively() }
    }

    companion object {
        internal fun fitsHeap(cycle: Int, target: Int, available: Long): Boolean {
            require(cycle > 0 && target >= 0)
            val required = (cycle.toLong() + target.toLong()) * 8L
            return available >= 16L*1024*1024 && required <= (available - 16L*1024*1024)/2
        }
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
