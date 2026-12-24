package com.musicstudiopro.sfz

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.musicstudiopro.BundledAssetCache
import com.musicstudiopro.ProcessingProgress
import com.musicstudiopro.replacement.AlignedWav
import java.io.File
import java.io.RandomAccessFile
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlin.math.roundToInt

/** CPU inference for the pinned ONNX conversion of the supplied E-GMD checkpoint.
 * 44.1kHz mono input and 100 Hz onset/velocity predictions. Context overlap is
 * cropped at exact hop boundaries, so changing the kit never reruns inference. */
internal object EgmdDrumTranscriber {
    const val MODEL_SHA="23d4b05ce7e9715bdb4396823d68bc886e8a958fa9f6266c0f7132b78098b521"
    private const val HOP=441
    private const val CENTRAL=1000  // 10 seconds
    private const val CONTEXT=200  // 2 seconds each side
    private val pitches=intArrayOf(36,38,48,42,51,53,49,75)
    private fun digest(file:File,cancelled:()->Boolean):String {
        val hash=MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer=ByteArray(65536)
            while(true){if(cancelled())throw CancellationException();val n=input.read(buffer);if(n<0)break;hash.update(buffer,0,n)}
        }
        return hash.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
    }
    class NoUsableDrumHits(stem:String):IllegalArgumentException("AI did not find usable "+DrumStemPolicy.label(stem)+" hits. Original stem retained.")
    @Synchronized
    fun transcribe(context:Context,source:File,profile:DrumRhythmAlignment.Profile,
                   referenceBpm:Double?,cancelled:()->Boolean,stemId:String="drums"):File {
        val frames=AlignedWav.frames(source)
        require(profile.frames==frames)
        val allowed=DrumStemPolicy.notes(stemId)
        val threshold=DrumStemPolicy.threshold(stemId)
        val tempo=DrumRhythmAlignment.validBpm(referenceBpm)?:profile.bpm
        val model=BundledAssetCache.get(context,"models/oaf_drums.onnx",File(context.cacheDir,"egmd-oaf-drums.onnx"),cancelled)
        require(digest(model,cancelled)==MODEL_SHA) {"E-GMD model checksum mismatch"}
        val folder=File(context.filesDir,if(stemId=="drums_residual")"drum-midi-v3" else "drum-midi-v4");check(folder.isDirectory||folder.mkdirs())
        // Cache is keyed by original drum bytes, model identity and timing policy.
        val dest=File(folder,digest(source,cancelled)+"-"+MODEL_SHA.take(12)+(if(stemId=="drums_residual")"-v3-" else "-v4-")+stemId+"-"+(tempo?.times(1000)?.roundToInt()?:0)+".mid")
        if(dest.isFile){
            if(runCatching{DrumMidi.read(dest,frames).let{events->events.any{it.on}&&events.all{it.note in allowed}}}.getOrDefault(false))return dest
            check(dest.delete()) {"Cannot repair incomplete drum transcription cache"}
        }
        val env=OrtEnvironment.getEnvironment()
        val predictions=ArrayList<DrumRhythmAlignment.Prediction>()
        val bestProb=FloatArray(pitches.size)
        val bestVelocity=FloatArray(pitches.size)
        val bestFrame=LongArray(pitches.size)
        fun finish(k:Int){
            if(pitches[k] in allowed && bestProb[k]>threshold){
                val frame=bestFrame[k]*HOP
                if(frame<frames) {
                    require(predictions.size<250000){"Too many drum hits"}
                    predictions.add(DrumRhythmAlignment.Prediction(frame,pitches[k],
                        (bestVelocity[k].coerceIn(0f,1f)*127).roundToInt().coerceIn(1,127),bestProb[k]))
                }
            }
            bestProb[k]=0f
        }
        val total=(frames+HOP-1)/HOP
        OrtSession.SessionOptions().use { options->
            options.setIntraOpNumThreads(2)
            env.createSession(model.absolutePath,options).use { session->
                require(session.inputNames==setOf("waveform") && session.outputNames.containsAll(listOf("onset_probs","velocity"))) {"Unexpected E-GMD model interface"}
                RandomAccessFile(source,"r").use { input ->
                    var position=0L
                    while(position<total){
                        if(cancelled())throw CancellationException()
                        val first=maxOf(0L,position-CONTEXT)
                        val end=minOf(total,position+CENTRAL+CONTEXT)
                        val startSample=first*HOP
                        val length=minOf(frames-startSample,(end-first)*HOP).toInt()
                        val wave=FloatArray(maxOf(2049,length))
                        input.seek(44+startSample*4)
                        val bytes=ByteArray(length*4);input.readFully(bytes)
                        fun signed(i:Int):Int = ((bytes[i].toInt() and 255) or (bytes[i+1].toInt() shl 8)).toShort().toInt()
                        for(i in 0 until length) wave[i]=(signed(i*4)+signed(i*4+2))/65536f
                        OnnxTensor.createTensor(env,FloatBuffer.wrap(wave),longArrayOf(1,wave.size.toLong())).use { tensor->
                            session.run(mapOf("waveform" to tensor)).use { result->
                                fun rows(name:String):Array<*>{
                                    val batch=result.get(name).orElseThrow{IllegalStateException("Missing E-GMD output "+name)}.value as Array<*>
                                    require(batch.size==1);return batch[0] as Array<*>
                                }
                                val probabilities=rows("onset_probs");val velocities=rows("velocity")
                                require(probabilities.size==velocities.size && probabilities.size==wave.size/HOP+1)
                                val until=minOf(total,position+CENTRAL)
                                for(f in position until until){
                                    val offset=(f-first).toInt()
                                    val p=probabilities[offset] as FloatArray;val v=velocities[offset] as FloatArray
                                    require(p.size==pitches.size && v.size==pitches.size)
                                    for(k in pitches.indices){
                                        require(p[k].isFinite() && v[k].isFinite() && p[k] in 0f..1f)
                                        // Contiguous detections are one onset; choose their strongest
                                        // frame and its original predicted velocity, not a beat snap.
                                        if(pitches[k] in allowed && p[k]>threshold){
                                            if(p[k]>bestProb[k]){bestProb[k]=p[k];bestVelocity[k]=v[k];bestFrame[k]=f}
                                        } else finish(k)
                                    }
                                }
                            }
                        }
                        position=minOf(total,position+CENTRAL)
                        ProcessingProgress.report("AI drum transcription",position,total)
                    }
                }
            }
        }
        for(k in pitches.indices)finish(k)
        val hits=DrumRhythmAlignment.refine(predictions,profile,cancelled)
        if(hits.isEmpty())throw NoUsableDrumHits(stemId)
        if(cancelled())throw CancellationException()
        DrumMidi.write(hits,dest,frames,tempo)
        check(DrumMidi.read(dest,frames).any{it.on})
        return dest
    }
}
