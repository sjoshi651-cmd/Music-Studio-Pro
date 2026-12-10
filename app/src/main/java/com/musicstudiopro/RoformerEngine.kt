package com.musicstudiopro

import ai.onnxruntime.*
import java.io.File
import java.io.RandomAccessFile
import java.io.DataOutputStream
import android.content.Context
import android.os.SystemClock
import java.util.concurrent.CancellationException
import kotlin.math.*
import org.json.JSONObject

/** Local-only inference. Diagnostic exports are rejected by default. */
class RoformerEngine(private val context:Context?=null) {
    data class Model(val file:File,val target:String,val sha:String,val spec:RoformerSpectral.Spec,val diagnostic:Boolean) {
        companion object {
            fun read(file:File,manifest:File):Model {
                require(manifest.isFile && manifest.length() in 1L..65536L)
                require(file.isFile && file.length() in 1L..800L*1024*1024)
                val j=JSONObject(manifest.readText())
                val diagnostic=j.getBoolean("diagnostic_only")
                val st=j.getJSONObject("stft")
                require(j.getInt("audio_samples") in 2049..441000)
                require(st.getInt("n_fft")==2048 && st.getInt("hop_length")==512 && st.getInt("win_length")==2048)
                if (!diagnostic) {
                    val profile=j.optString("runtime_profile")
                    if(profile=="mobile-fp32-q32-4s-v1") {
                        require(j.getInt("audio_samples")==176400 &&
                            j.getString("checkpoint_sha256").matches(Regex("[0-9a-f]{64}")) &&
                            j.getDouble("attention_relative_l2") in 0.0..0.0002)
                    } else require(profile.isEmpty() && j.getInt("audio_samples")==441000)
                    require(!st.getBoolean("normalized") && j.getBoolean("zero_dc"))
                }
                val spec=RoformerSpectral.Spec(j.getInt("audio_samples"),j.getInt("channels"),st.getInt("n_fft"),st.getInt("hop_length"),st.getInt("win_length"),st.getBoolean("normalized"),j.getBoolean("zero_dc"))
                require(j.getInt("sample_rate")==44100 && spec.channels==2)
                require(j.getString("source_revision")=="0677941f9cdfd891a6bc3336229244e197035327")
                require(j.getDouble("mask_error") in 0.0..0.001 && j.getDouble("waveform_error") in 0.0..0.001)
                require(file.length()==j.getLong("onnx_bytes"))
                val target=j.getString("target")
                require(target in AdvancedStemPipeline.allTargets)
                val expectedShape=listOf(1,spec.frames,spec.width)
                for (field in listOf("input_shape","output_shape")) {
                    val shape=j.getJSONArray(field)
                    require(shape.length()==3 && (0 until 3).map { shape.getInt(it) }==expectedShape) { "Manifest tensor shape mismatch" }
                }
                val sha=j.getString("onnx_sha256")
                require(sha.matches(Regex("[0-9a-f]{64}")))
                return Model(file,target,sha,spec,diagnostic)
            }
        }
    }
    fun separate(model:Model,other:File,output:File,allowDiagnostic:Boolean=false,cancelled:()->Boolean={false},progress:(Long,Long)->Unit={_,_->}) {
        require(!model.diagnostic || allowDiagnostic){"Production parity required"}
        require(other.name==AdvancedStemPipeline.parentFor(model.target)+".wav"){"RoFormer requires the matching six-stem parent"}
        require(output.canonicalFile!=other.canonicalFile && output.canonicalFile!=model.file.canonicalFile)
        require(!output.exists())
        ModelManager.verifyDigest(model.file,model.sha)
        val probe=!model.diagnostic && OtherRuntime.eligible(context)
        try { separateOnce(model,other,output,cancelled,progress,probe) }
        catch(e:Exception) {
            if(!probe || cancelled() || e is CancellationException || (e !is OrtException && e !is IllegalStateException && e !is IllegalArgumentException)) throw e
            if(output.exists()) throw e
            android.util.Log.w("OtherProvider","Provider attempt failed; restarting specialist on CPU",e)
            SwSessionPool.clear()
            separateOnce(model,other,output,cancelled,progress,false)
        }
    }

    private fun separateOnce(model:Model,other:File,output:File,cancelled:()->Boolean,
        progress:(Long,Long)->Unit,probe:Boolean) {
        val expectedFrames=com.musicstudiopro.replacement.AlignedWav.frames(other)
        require(requireNotNull(output.absoluteFile.parentFile).usableSpace>=other.length()+16L*1024*1024) { "Insufficient storage for refined stem" }
        val threads=OtherRuntime.threads(context,model.sha)
        val s=model.spec;val w=s.samples;val overlap=w/4
        val count=Math.multiplyExact(s.frames,s.width)
        var holder:SwSessionPool.Holder?=null
        var successful=false
        var nnapi=false
        var elapsed=0L;var windows=0
        val path=model.file.canonicalPath
        SwSessionPool.retainOnlyPath(path)
        require(output.createNewFile())
        try {
            RandomAccessFile(other,"r").use { src ->
                val frames=expectedFrames
                val header=ByteArray(44);src.readFully(header)
                val tail=FloatArray(2*overlap)
                val audio=FloatArray(2*w)
                val pcm=ByteArray(4*w)
                val spectral=FloatArray(count)
                val mask=FloatArray(count)
                val wave=FloatArray(2*w)
                val workspace=RoformerSpectral.Workspace(s)
                fun encodeAt(start:Long,valid:Int) {
                    if(cancelled()) throw CancellationException()
                    audio.fill(0f)
                    src.seek(44+start*4)
                    src.readFully(pcm,0,valid*4)
                    if(!NativeAudioDsp.unpack(pcm,audio,valid,w)) {
                        for(i in 0 until valid) for(c in 0..1) {
                            val p=4*i+2*c
                            val value=(pcm[p].toInt() and 255) or (pcm[p+1].toInt() shl 8)
                            audio[c*w+i]=value.toShort()/32768f
                        }
                    }
                    RoformerSpectral.encode(audio,s,spectral,workspace,true)
                }
                if(probe) {
                    encodeAt(0,minOf(w.toLong(),frames).toInt())
                    nnapi=OtherRuntime.probe(model,threads,spectral,workspace,cancelled)
                }
                if(cancelled()) throw CancellationException()
                val key=OtherRuntime.key(model,threads,nnapi)
                holder=SwSessionPool.acquire(key) { OtherRuntime.create(model,threads,nnapi) }
                val session=requireNotNull(holder).session
                require(session.inputNames==setOf("spectral") && session.outputNames==setOf("mask"))
                android.util.Log.i("OtherRuntime","target=${model.target} threads=$threads native=${NativeAudioDsp.available} neon=${NativeAudioDsp.neonAvailable} nnapi=$nnapi reusable=true")
                DataOutputStream(output.outputStream().buffered()).use { dst ->
                    dst.write(header)
                    OtherRuntime.MaskBuffers(s,nnapi).use { tensors ->
                        var start=0L
                        while(start<frames) {
                            if(cancelled()) throw CancellationException()
                            val valid=minOf(w.toLong(),frames-start).toInt()
                            val last=start+valid==frames
                            val emit=if(last)valid else w-overlap
                            encodeAt(start,valid)
                            val before=SystemClock.elapsedRealtimeNanos()
                            tensors.run(session,spectral,mask,cancelled)
                            elapsed+=SystemClock.elapsedRealtimeNanos()-before;windows++
                            if(cancelled()) throw CancellationException()
                            RoformerSpectral.reconstruct(spectral,mask,s,wave,workspace,true)
                            for(i in 0 until emit) for(c in 0..1) {
                                val a=if(start>0 && i<overlap)(i+1f)/(overlap+1f) else 1f
                                val v=if(a<1f)tail[c*overlap+i]*(1-a)+wave[c*w+i]*a else wave[c*w+i]
                                require(v.isFinite())
                                dst.writeShort(java.lang.Short.reverseBytes((v.coerceIn(-1f,1f)*32767).roundToInt().toShort()).toInt())
                            }
                            if(!last) for(c in 0..1) wave.copyInto(tail,c*overlap,c*w+w-overlap,c*w+w)
                            progress(start+emit,frames)
                            if(last)break
                            start+=w-overlap
                        }
                    }
                }
            }
            check(com.musicstudiopro.replacement.AlignedWav.valid(output,44100,expectedFrames))
            if(cancelled()) throw CancellationException()
            if(!nnapi) OtherRuntime.record(context,model.sha,threads,elapsed,windows)
            successful=true
        } catch(t:Throwable) { output.delete();throw t }
        finally {
            holder?.let { h ->
                val keep=successful && !nnapi && !model.diagnostic &&
                    (context?.let { runCatching { SwRuntimePolicy.warmCacheAllowed(it) }.getOrDefault(false) } ?: false)
                runCatching { SwSessionPool.release(h,keep) }
            }
        }
    }
}
