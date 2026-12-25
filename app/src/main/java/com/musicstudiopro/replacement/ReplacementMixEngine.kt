package com.musicstudiopro.replacement

import android.content.Context
import com.musicstudiopro.portable.VolumeFader
import java.io.File
import java.util.concurrent.CancellationException

/** Worker-thread orchestration; one immutable selection snapshot per full-length preview. */
class ReplacementMixEngine(private val context: Context) {
    data class Replacement(val midi: File, val choice: InstrumentSynthesis.Choice)
    @Synchronized
    fun render(originals: Map<String,File>, replacements: Map<String,Replacement>,
               frames: Long, cancelled: () -> Boolean = { false },
               progress: (Double) -> Unit = {}): File =
        renderInternal(originals,replacements,frames,emptyMap(),emptyMap(),false,cancelled,progress)
    /** One shared gain path for original, synthesized MIDI and SFZ audio.
     * Fixed master headroom preserves fader boosts without clipping or warnings. */
    @Synchronized
    fun renderWithVolumes(originals:Map<String,File>,replacements:Map<String,Replacement>,frames:Long,
        volumes:Map<String,Int>,cancelled:()->Boolean={false},progress:(Double)->Unit={}):File =
        renderInternal(originals,replacements,frames,volumes.mapValues{VolumeFader.fromStored(it.value.toDouble())},emptyMap(),true,cancelled,progress)

    /** SFZ references identify precisely the stems routed to a rendered kit.
     * Match both SF2 synthesis and rendered SFZ audio against their original
     * stem levels at unity before the same independent fader is applied. Residual composites are excluded
     * to preserve the already retained original audio at unity. */
    @Synchronized
    fun renderWithSfzVolumes(originals:Map<String,File>,replacements:Map<String,Replacement>,frames:Long,
        volumes:Map<String,Int>,sfzReferences:Map<String,File>,
        cancelled:()->Boolean={false},progress:(Double)->Unit={}):File =
        renderInternal(originals,replacements,frames,volumes.mapValues{VolumeFader.fromStored(it.value.toDouble())},sfzReferences,true,cancelled,progress)

    /** Actual dB fader path, with exact fixed-point amplitude gains. */
    @Synchronized
    fun renderWithFaderGains(originals:Map<String,File>,replacements:Map<String,Replacement>,frames:Long,
        gains:Map<String,Int>,sfzReferences:Map<String,File> = emptyMap(),
        cancelled:()->Boolean={false},progress:(Double)->Unit={}):File =
        renderInternal(originals,replacements,frames,gains,sfzReferences,true,cancelled,progress)

    /** Prepare aligned sources once, keeping only the temporary synthesized PCM.
     * The live player and WAV renderer use the same trim and fixed headroom math. */
    internal fun prepareLive(originals:Map<String,File>,replacements:Map<String,Replacement>,frames:Long,
        references:Map<String,File> = emptyMap(),cancelled:()->Boolean={false}):LiveMixSource {
        require(originals.isNotEmpty()&&replacements.keys.all{it in originals}&&references.keys.all{it in originals&&it !in replacements})
        val work=File(context.cacheDir,"live-mix-"+java.util.UUID.randomUUID());check(work.mkdir())
        try{
            val synth=InstrumentSynthesis(context)
            val inputs=originals.toSortedMap().entries.mapIndexed{i,(id,wav)->
                if(cancelled())throw CancellationException()
                require(AlignedWav.valid(wav,44100,frames)){"Invalid aligned stem: $id"}
                val replacement=replacements[id]
                if(replacement!=null){
                    val pcm=File(work,"$i.pcm")
                    synth.render(replacement.choice,replacement.midi,pcm,frames,cancelled)
                    val trim=if(id=="drums_residual")1f else ReplacementLevelMatch.trimPcm(wav,pcm,frames,cancelled)
                    FaderMixPlan.Input(id,pcm,0,trim)
                }else{
                    val dry=references[id]
                    val trim=if(dry==null||id=="drums_residual")1f else ReplacementLevelMatch.trimWav(dry,wav,frames,cancelled)
                    FaderMixPlan.Input(id,wav,44,trim)
                }
            }
            val plan=FaderMixPlan.prepare(inputs,frames,cancelled)
            if(cancelled())throw CancellationException()
            return LiveMixSource(plan,work)
        }catch(t:Throwable){work.deleteRecursively();throw t}
    }

    private fun renderInternal(originals:Map<String,File>,replacements:Map<String,Replacement>,
        frames:Long,volumes:Map<String,Int>,sfzReferences:Map<String,File>,faderHeadroom:Boolean,cancelled:()->Boolean,
        progress:(Double)->Unit):File {
        require(volumes.keys.all{it in originals}&&volumes.values.all(VolumeFader::valid))
        require(originals.isNotEmpty() && replacements.keys.all { it in originals })
        require(sfzReferences.keys.all{it in originals&&it !in replacements})
        require(frames in 1..1073741814L)
        val source = originals.toSortedMap()
        val choices = replacements.toMap()
        require(source.values.map { it.canonicalPath }.distinct().size == source.size)
        val work = File(context.cacheDir,"replacement-work-"+java.util.UUID.randomUUID())
        check(work.mkdirs())
        try {
            val tracks = ArrayList<PcmMixRenderer.Track>()
            val synthesis = InstrumentSynthesis(context)
            for ((index,entry) in source.entries.withIndex()) {
                if(cancelled()) throw CancellationException()
                val (name,wav)=entry
                require(AlignedWav.valid(wav,44100,frames)) { "Invalid aligned stem: $name" }
                val pcm=File(work,"track-$index.pcm")
                val replacement=choices[name]
                if(replacement!=null) {
                    synthesis.render(replacement.choice,replacement.midi,pcm,frames,cancelled)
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
                val reference=sfzReferences[name]
                val trim=when {
                    !faderHeadroom || name=="drums_residual" -> 1f
                    replacement!=null -> ReplacementLevelMatch.trimPcm(wav,pcm,frames,cancelled)
                    reference!=null -> ReplacementLevelMatch.trimWav(reference,wav,frames,cancelled)
                    else -> 1f
                }
                tracks.add(PcmMixRenderer.Track(pcm,VolumeFader.linear(volumes[name]?:VolumeFader.UNITY),trim=trim,gainUnits=if(faderHeadroom)volumes[name]?:VolumeFader.UNITY else null))
                progress(0.8*(index+1)/source.size)
            }
            check(work.usableSpace>=44+frames*4+16L*1024*1024)
            val renderer=FullTrackRenderer(File(context.cacheDir,"replacement-full-mixes"))
            val report:(Double)->Unit={progress(0.8+0.2*it)}
            return if(faderHeadroom)renderer.renderFaders(tracks,44100,frames,cancelled,report)
                else renderer.render(tracks,44100,frames,cancelled,report)
        } finally { work.deleteRecursively() }
    }
}
