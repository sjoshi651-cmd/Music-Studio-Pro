package com.musicstudiopro

import ai.onnxruntime.*
import android.content.Context
import android.net.Uri
import com.musicstudiopro.replacement.AlignedWav
import org.json.JSONObject
import java.io.*
import java.nio.FloatBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** Candidate multi-head runtime. Activate only with a pinned, Android-parity-tested manifest.
 * The checkpoint itself is not an Android ONNX model. Never use a diagnostic conversion.
 */
internal class MultiRoformerEngine(private val profile:RuntimeProfile=RuntimeProfile.OPTIMIZED) {
    enum class RuntimeProfile(val maxThreads:Int,val graphOptimization:Boolean,val reuseBuffers:Boolean) {
        BASELINE(2,false,false), THREADS4(4,false,false), GRAPH4(4,true,false), OPTIMIZED(4,true,true);
        fun threads()=Runtime.getRuntime().availableProcessors().coerceIn(1,maxThreads)
        fun configure(opts:OrtSession.SessionOptions) {
            opts.setIntraOpNumThreads(threads());opts.setInterOpNumThreads(1)
            opts.setMemoryPatternOptimization(false);opts.setCPUArenaAllocator(false)
            opts.setOptimizationLevel(if(graphOptimization) OrtSession.SessionOptions.OptLevel.BASIC_OPT else OrtSession.SessionOptions.OptLevel.NO_OPT)
            if(reuseBuffers) {
                opts.addConfigEntry("session.disable_prepacking","1")
                opts.addConfigEntry("session.intra_op.allow_spinning","0")
                opts.addConfigEntry("session.inter_op.allow_spinning","0")
            }
        }
    }
    companion object {
        fun inferenceThreads() = RuntimeProfile.OPTIMIZED.threads()
        val swNames = listOf("bass","drums","other","vocals","guitar","piano")
        private const val SW_CHECKPOINT_SHA = "24e7d35ee9c64415673d3fd33e06a67cac2c103c5df6267ba1576459c775916e"
    }
    data class Model internal constructor(val kind:String, val graph:File, val stems:List<String>,
        val outputs:List<String>, val spec:RoformerSpectral.Spec)

    fun readVerified(root:File, kind:String, manifestSha:String):Model = read(root,kind,manifestSha,true)

    internal fun readCandidate(root:File, manifestSha:String):Model = read(root,"sw",manifestSha,false)

    private fun read(root:File, kind:String, manifestSha:String, requireAndroid:Boolean):Model {
        require(kind=="sw") { "Only the six-stem SW checkpoint is supported" }
        val manifest=File(root,"manifest.json")
        require(manifest.isFile && manifest.length() in 1L..262144L)
        ModelManager.verifyDigest(manifest,manifestSha)
        val j=JSONObject(manifest.readText())
        require(j.getString("kind")==kind && j.getString("checkpoint_sha256")==SW_CHECKPOINT_SHA)
        require(!requireAndroid || j.getBoolean("android_verified")) { "Android numerical parity required before activation" }
        require(j.getInt("sample_rate")==44100 && j.getInt("channels")==2)
        fun strings(key:String)=j.getJSONArray(key).let { a -> (0 until a.length()).map { a.getString(it) } }
        val stems=strings("stems")
        require(stems.distinct().size==stems.size && stems.all { it.matches(Regex("[a-z0-9_-]+")) })
        require(stems==swNames)
        val outputs=strings("outputs")
        require(outputs==stems.indices.map { "mask_"+it })
        val stft=j.getJSONObject("stft")
        val spec=RoformerSpectral.Spec(j.getInt("audio_samples"),2,stft.getInt("n_fft"),stft.getInt("hop_length"),
            stft.getInt("win_length"),stft.getBoolean("normalized"),j.getBoolean("zero_dc"))
        require(spec.samples==176400 && spec.n==2048 && spec.win==2048 && spec.hop in 1..2048)
        val shape=j.getJSONArray("input_shape")
        require(shape.length()==3 && (0 until 3).map { shape.getInt(it) }==listOf(1,spec.frames,spec.width))
        val files=j.getJSONObject("files")
        val names=files.keys().asSequence().toSet()
        val graphName="$kind-production.onnx"
        require(graphName in names && names.all { it.matches(Regex("[A-Za-z0-9_.-]+")) && it!="." && it!=".." })
        for(name in names) {
            val f=File(root,name)
            require(f.canonicalFile.parentFile==root.canonicalFile && f.isFile)
            val record=files.getJSONObject(name)
            require(f.length()==record.getLong("bytes"))
            ModelManager.verifyDigest(f,record.getString("sha256"))
        }
        val metrics=j.getJSONObject("metrics")
        require(metrics.keys().asSequence().toSet()==stems.toSet())
        for(name in stems) {
            val metric=metrics.getJSONObject(name)
            require(metric.getDouble("mask_relative_l2") in 0.0..0.001 &&
                metric.getDouble("waveform_relative_l2") in 0.0..0.001)
        }
        return Model(kind,File(root,graphName),stems,outputs,spec)
    }

    /** Extract only the pinned bundle, using checksum-verified private cache files. */
    fun bundled(context:Context,manifestSha:String,cancelled:()->Boolean):Model {
        val root=File(context.filesDir,"ai-models/multi-roformer/sw")
        val manifest=BundledAssetCache.get(context,"models/sw/manifest.json",File(root,"manifest.json"),cancelled)
        ModelManager.verifyDigest(manifest,manifestSha)
        val files=JSONObject(manifest.readText()).getJSONObject("files")
        for(name in files.keys()) {
            require(name.matches(Regex("[A-Za-z0-9_.-]+")) && name!="." && name!="..")
            BundledAssetCache.get(context,"models/sw/"+name,File(root,name),cancelled)
        }
        return readVerified(root,"sw",manifestSha)
    }

    /** Stream decoded source into canonical, aligned PCM; no legacy separator is involved. */
    fun decode(context:Context,uri:Uri,output:File,cancelled:()->Boolean):Long {
        require(!output.exists())
        try {
            var rate0=0
            var frames=0L
            RandomAccessFile(output,"rw").use { dst ->
                dst.write(ByteArray(44))
                val queue=java.util.ArrayDeque<Float>()
                var left:BasicPitchEngine.Resampler?=null
                var right:BasicPitchEngine.Resampler?=null
                fun write(v:Float) {
                    val a=queue.removeFirst()
                    require(a.isFinite() && v.isFinite())
                    dst.writeShort(java.lang.Short.reverseBytes((a.coerceIn(-1f,1f)*32767).roundToInt().toShort()).toInt())
                    dst.writeShort(java.lang.Short.reverseBytes((v.coerceIn(-1f,1f)*32767).roundToInt().toShort()).toInt())
                    frames++
                    require(frames<=AlignedWav.MAX_FRAMES)
                    if(frames%4096L==0L && cancelled()) throw java.util.concurrent.CancellationException()
                }
                AudioDecoder.decode(context,uri,cancelled) { pcm,rate,channels ->
                    if(rate0==0) {
                        rate0=rate
                        left=BasicPitchEngine.Resampler(rate,44100) { queue.addLast(it) }
                        right=BasicPitchEngine.Resampler(rate,44100,::write)
                    }
                    require(rate==rate0 && channels in 1..2)
                    for(i in pcm.indices step channels) {
                        left!!.accept(pcm[i]);right!!.accept(pcm[i+channels-1])
                    }
                }
                left?.finish();right?.finish()
                require(queue.isEmpty() && frames>0 && !cancelled())
                dst.seek(0)
                dst.write(header(frames))
            }
            check(AlignedWav.valid(output,44100,frames))
            return frames
        } catch(t:Throwable) { output.delete();throw t }
    }

    private fun header(frames:Long):ByteArray {
        require(frames in 1..AlignedWav.MAX_FRAMES)
        val bytes=ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun i(v:Long)=out.writeInt(Integer.reverseBytes(v.toInt()))
            fun s(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
            out.writeBytes("RIFF");i(36+frames*4);out.writeBytes("WAVEfmt ");i(16)
            s(1);s(2);i(44100);i(176400);s(4);s(16);out.writeBytes("data");i(frames*4)
        }
        return bytes.toByteArray()
    }

    /** Short mobile windows bound attention memory; all six outputs share one inference pass. */
    fun separate(model:Model,input:File,dir:File,cancelled:()->Boolean={false},
        progress:(Long,Long)->Unit={_,_->}):Map<String,File> {
        require(model.kind=="sw" && model.stems==swNames)
        val frames=AlignedWav.frames(input)
        require(!dir.exists() && requireNotNull(dir.parentFile).usableSpace >=
            model.stems.size.toLong()*(44+frames*4)+16L*1024*1024)
        check(dir.mkdirs())
        val files=model.stems.associateWith { File(dir,it+".wav") }
        val streams=ArrayList<DataOutputStream>()
        try {
            for(name in model.stems) {
                val stream=DataOutputStream(files.getValue(name).outputStream().buffered())
                streams.add(stream);stream.write(header(frames))
            }
            val spec=model.spec
            val window=spec.samples
            val overlap=window/4
            val stride=window-overlap
            val tail=Array(model.stems.size) { FloatArray(2*overlap) }
            val shape=longArrayOf(1,spec.frames.toLong(),spec.width.toLong())
            val env=OrtEnvironment.getEnvironment()
            val reusableAudio=if(profile.reuseBuffers) FloatArray(2*window) else null
            val reusableSpectral=if(profile.reuseBuffers) FloatArray(spec.frames*spec.width) else null
            val reusableMask=if(profile.reuseBuffers) FloatArray(spec.frames*spec.width) else null
            val reusableInput=if(profile.reuseBuffers) ByteBuffer.allocateDirect(Math.multiplyExact(spec.frames*spec.width,4)).order(ByteOrder.nativeOrder()).asFloatBuffer() else null
            android.util.Log.i("SWMemory","Starting SW profile=${profile.name} threads=${profile.threads()} samples=${spec.samples}")
            progress(0,frames)
            RandomAccessFile(input,"r").use { src ->
                OrtSession.SessionOptions().use { opts ->
                    profile.configure(opts)
                    env.createSession(model.graph.absolutePath,opts).use { session ->
                        require(session.inputNames==setOf("spectral") && session.outputNames==model.outputs.toSet())
                        var start=0L
                        while(start<frames) {
                            if(cancelled()) throw java.util.concurrent.CancellationException()
                            val valid=minOf(window.toLong(),frames-start).toInt()
                            val last=start+valid==frames
                            val emit=if(last)valid else stride
                            val audio=reusableAudio?.also { it.fill(0f) } ?: FloatArray(2*window)
                            src.seek(44+start*4)
                            for(i in 0 until valid) for(ch in 0..1)
                                audio[ch*window+i]=java.lang.Short.reverseBytes(src.readShort())/32768f
                            val spectral=RoformerSpectral.encode(audio,spec,reusableSpectral ?: FloatArray(spec.frames*spec.width))
                            val inputBuffer=reusableInput?.apply { clear();put(spectral);flip() } ?: FloatBuffer.wrap(spectral)
                            OnnxTensor.createTensor(env,inputBuffer,shape).use { tensor ->
                                CancellableOrt.run(session,mapOf("spectral" to tensor),model.outputs.toSet(),cancelled).use { result ->
                                for(k in model.stems.indices) {
                                    check(!cancelled())
                                    val name=model.outputs[k]
                                    val mask=reusableMask ?: FloatArray(spectral.size)
                                        val value=result.get(name).get() as OnnxTensor
                                        require(value.info.shape.contentEquals(shape))
                                        val buf=value.floatBuffer
                                        require(buf.remaining()==mask.size);buf.get(mask)
                                    val wave=RoformerSpectral.reconstruct(spectral,mask,spec)
                                    for(i in 0 until emit) for(ch in 0..1) {
                                        val weight=if(start>0 && i<overlap)(i+1f)/(overlap+1f) else 1f
                                        val value=if(weight<1f)tail[k][ch*overlap+i]*(1-weight)+wave[ch*window+i]*weight else wave[ch*window+i]
                                        require(value.isFinite())
                                        streams[k].writeShort(java.lang.Short.reverseBytes((value.coerceIn(-1f,1f)*32767).roundToInt().toShort()).toInt())
                                    }
                                    if(!last) for(ch in 0..1)
                                        wave.copyInto(tail[k],ch*overlap,ch*window+stride,ch*window+window)
                                }
                                }
                            }
                            progress(start+emit,frames)
                            if(last)break
                            start+=stride
                        }
                    }
                }
            }
            streams.forEach { it.close() }
            check(files.values.all { AlignedWav.valid(it,44100,frames) })
            return files
        } catch(t:Throwable) {
            streams.forEach { runCatching { it.close() } }
            dir.deleteRecursively();throw t
        } finally { streams.forEach { runCatching { it.close() } } }
    }
}
