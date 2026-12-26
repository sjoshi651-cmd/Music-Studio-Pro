package com.musicstudiopro.sfz

import com.musicstudiopro.replacement.AlignedWav
import java.io.File
import java.util.concurrent.CancellationException

/** Real sfizz native sampler. Output is canonical stereo 44.1 kHz PCM WAV. */
internal object SfizzEngine {
    val available:Boolean by lazy {runCatching {System.loadLibrary("musicstudio_sfizz")}.isSuccess}
    private external fun renderNative(path:String,out:String,frames:Long,eventFrames:LongArray,
        notes:IntArray,velocities:IntArray,ons:BooleanArray,compensate:Boolean,bpm:Float,cancelled:()->Boolean):Long
    private external fun inspectNative(path:String):Int
    fun inspect(preset:File):Int {
        check(available) {"sfizz native engine is not installed in this build"}
        val regions=inspectNative(preset.canonicalPath)
        require(regions>0) {"SFZ could not load any playable regions. Check the sample folder."}
        return regions
    }
    fun render(preset:File,events:List<DrumMidi.Event>,frames:Long,dest:File,cancelled:()->Boolean={false}):File =
        renderInternal(preset,events,frames,dest,false,null,cancelled)

    /** Pre-trigger sampled attacks when needed, with offline preroll. The
     * original musical event times and output duration never change. */
    fun renderAligned(preset:File,events:List<DrumMidi.Event>,frames:Long,dest:File,
                      referenceBpm:Double?,cancelled:()->Boolean={false}):File =
        renderInternal(preset,events,frames,dest,true,referenceBpm,cancelled)

    private fun renderInternal(preset:File,events:List<DrumMidi.Event>,frames:Long,dest:File,
                               compensate:Boolean,referenceBpm:Double?,cancelled:()->Boolean):File {
        check(available) {"sfizz native engine is not installed in this build"}
        require(preset.isFile && preset.extension.equals("sfz",true))
        require(frames in 1..AlignedWav.MAX_FRAMES && !dest.exists())
        require(events.isNotEmpty() && events.size<=500000 && events.any{it.on})
        require(events.zipWithNext().all{(a,b)->a.frame<=b.frame} && events.all{it.frame in 0 until frames && it.note in 0..127 && it.velocity in 0..127})
        val parent=requireNotNull(dest.absoluteFile.parentFile);check(parent.isDirectory || parent.mkdirs())
        check(parent.usableSpace>=44+frames*4+16L*1024*1024) {"Insufficient render storage"}
        val temporary=File.createTempFile("sfizz-", ".part",parent)
        try {
            if(cancelled())throw CancellationException()
            val actual=renderNative(preset.canonicalPath,temporary.absolutePath,frames,events.map{it.frame}.toLongArray(),
                events.map{it.note}.toIntArray(),events.map{it.velocity}.toIntArray(),BooleanArray(events.size){events[it].on},compensate,
                (DrumRhythmAlignment.validBpm(referenceBpm)?:120.0).toFloat(),cancelled)
            if(actual==-10L || cancelled())throw CancellationException()
            if(actual in -2127L..-2000L) error("SFZ attack delay is too long for safe correction (MIDI note "+(-actual-2000)+"). Choose another kit.")
            if(actual in -1127L..-1000L) error("Selected SFZ has no audible mapping for MIDI note "+(-actual-1000)+". Choose another compatible kit.")
            check(actual==frames && AlignedWav.valid(temporary,44100,frames)) {"SFZ render failed ($actual). Check sample files and MIDI mapping."}
            java.nio.file.Files.move(temporary.toPath(),dest.toPath())
            return dest
        }finally{temporary.delete()}
    }
}
