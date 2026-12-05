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
            val cache = File(context.cacheDir,"replacement-full-mixes")
            val cached = FullTrackRenderer(cache)
                .render(tracks,44100,frames,cancelled){progress(0.8+0.2*it)}
            cached.setLastModified(System.currentTimeMillis())
            // Give each preview independent ownership, even when A and B are identical.
            val owned = File.createTempFile("preview-", ".wav", context.cacheDir)
            try {
                cached.inputStream().buffered().use { input ->
                    owned.outputStream().buffered().use { out ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            if (cancelled()) throw CancellationException()
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer,0,n)
                        }
                    }
                }
                check(owned.length() == cached.length())
                owned
            } catch (e: Throwable) {
                owned.delete()
                throw e
            } finally {
                val entries = cache.listFiles().orEmpty().filter { it.isFile && it.name.matches(Regex("[0-9a-f]{64}\\.wav")) }.sortedBy { it.lastModified() }
                var total = entries.sumOf { it.length() }
                for (entry in entries) {
                    if (total <= 256L*1024*1024 && cache.usableSpace >= 128L*1024*1024) break
                    val bytes = entry.length()
                    if (entry.delete()) total -= bytes
                }
            }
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
