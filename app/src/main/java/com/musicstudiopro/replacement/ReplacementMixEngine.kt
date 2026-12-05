package com.musicstudiopro.replacement

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException

/** Worker-thread orchestration; one immutable selection snapshot per full-length preview. */
class ReplacementMixEngine(private val context: Context) {
    data class Replacement(val midi: File, val choice: InstrumentSynthesis.Choice)
    @Synchronized
    fun render(originals: Map<String,File>, replacements: Map<String,Replacement>,
               frames: Long, cancelled: () -> Boolean = { false },
               progress: (Double) -> Unit = {}): File = synchronized(SynthesisCheckpoint.mixLock) {
        require(originals.isNotEmpty() && replacements.keys.all { it in originals })
        require(frames in 1..1073741814L)
        val source = originals.toSortedMap()
        val choices = replacements.toMap()
        require(source.values.map { it.canonicalPath }.distinct().size == source.size)
        val work = File(context.cacheDir,"replacement-work-"+java.util.UUID.randomUUID())
        check(work.mkdirs())
        val checkpoints = SynthesisCheckpoint(File(context.cacheDir,"replacement-checkpoints"))
        try {
            checkpoints.prune()
            val tracks = ArrayList<PcmMixRenderer.Track>()
            val synthesis = InstrumentSynthesis(context)
            for ((index,entry) in source.entries.withIndex()) {
                if(cancelled()) throw CancellationException()
                val (name,wav)=entry
                validate(wav,frames)
                var pcm=File(work,"track-$index.pcm")
                val replacement=choices[name]
                if(replacement!=null) {
                    pcm = checkpoints.render(synthesis,replacement.choice,replacement.midi,frames,cancelled)
                } else {
                    check(work.usableSpace>=frames*4+16L*1024*1024)
                    wav.inputStream().buffered().use { input ->
                        var skip=44L
                        while(skip>0) {
                            val n=input.skip(skip)
                            check(n>0)
                            skip-=n
                        }
                        pcm.outputStream().buffered().use { out ->
                            val buffer=ByteArray(65536)
                            var remaining=frames*4
                            while(remaining>0) {
                                if(cancelled()) throw CancellationException()
                                val n=input.read(buffer,0,minOf(remaining,buffer.size.toLong()).toInt())
                                check(n>0)
                                out.write(buffer,0,n)
                                remaining-=n
                            }
                        }
                    }
                }
                check(pcm.length()==frames*4)
                tracks.add(PcmMixRenderer.Track(pcm))
                progress(0.8*(index+1)/source.size)
            }
            check(work.usableSpace>=44+frames*4+16L*1024*1024)
            FullTrackRenderer(File(context.cacheDir,"replacement-full-mixes"))
                .render(tracks,44100,frames,cancelled){progress(0.8+0.2*it)}
        } finally {
            work.deleteRecursively()
            runCatching { checkpoints.prune() }
        }
    }
    private fun validate(file: File, frames: Long) {
        require(file.isFile && file.length()==44+frames*4)
        RandomAccessFile(file,"r").use { f ->
            fun tag()=ByteArray(4).also{f.readFully(it)}.toString(Charsets.US_ASCII)
            fun u32()=Integer.reverseBytes(f.readInt()).toLong() and 0xffffffffL
            fun u16()=java.lang.Short.reverseBytes(f.readShort()).toInt() and 0xffff
            require(tag()=="RIFF" && u32()==36+frames*4 && tag()=="WAVE")
            require(tag()=="fmt " && u32()==16L && u16()==1 && u16()==2)
            require(u32()==44100L && u32()==176400L && u16()==4 && u16()==16)
            require(tag()=="data" && u32()==frames*4)
        }
    }
}
