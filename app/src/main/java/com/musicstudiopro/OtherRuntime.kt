package com.musicstudiopro

import ai.onnxruntime.*
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.EnumSet
import java.util.concurrent.CancellationException

/** Six GB specialists learn per-model CPU timings, bounded by memory/thermal safety. */
internal object OtherRuntime {
    private const val MIB=1024L*1024
    // Android exposes usable physical RAM, not the manufacturer's advertised capacity.
    // Approximate 6 GB class only; never route a 4 GB device to this new engine.
    internal fun sixGbClass(total:Long):Boolean = total in (5120*MIB) until (7168*MIB)
    internal fun advancedAllowed(total:Long,available:Long,low:Boolean):Boolean =
        sixGbClass(total) && available>=900*MIB && !low
    fun advancedAllowed(c:Context?):Boolean {
        if(c==null)return false
        val m=SwRuntimePolicy.memory(c)
        return advancedAllowed(m.totalMem,m.availMem,m.lowMemory)
    }
    internal fun cacheAllowed(total:Long,available:Long,low:Boolean,hot:Boolean):Boolean =
        sixGbClass(total) && available>=2500*MIB && !low && !hot
    fun cacheAllowed(c:Context):Boolean {
        val m=SwRuntimePolicy.memory(c)
        return cacheAllowed(m.totalMem,m.availMem,m.lowMemory,hot(c))
    }
    private fun hot(c:Context)=c.getSystemService(PowerManager::class.java).currentThermalStatus>=PowerManager.THERMAL_STATUS_MODERATE
    internal fun cap(cores:Int,total:Long,available:Long,low:Boolean,hot:Boolean):Int {
        val mib=1024L*1024
        if(!sixGbClass(total))return 1
        return minOf(cores.coerceIn(1,4),when {
            low || hot || available<900*mib -> 1
            available<1800*mib -> 2
            else -> 4
        })
    }
    private fun cap(c:Context):Int {
        val m=SwRuntimePolicy.memory(c)
        return cap(Runtime.getRuntime().availableProcessors(),m.totalMem,m.availMem,m.lowMemory,hot(c))
    }
    private fun prefs(c:Context)=c.getSharedPreferences("other-runtime-tuning-v117-final",Context.MODE_PRIVATE)
    internal fun choose(max:Int,measurement:(Int)->Long?):Int {
        require(max in 1..4)
        val choices=listOf(max,2,3,1).filter { it<=max }.distinct()
        return choices.firstOrNull { (measurement(it) ?: 0L)<=0L }
            ?: choices.minBy { measurement(it) ?: Long.MAX_VALUE }
    }
    fun threads(c:Context?,sha:String):Int {
        if(c==null)return 1
        val limit=cap(c)
        if(limit<4)return limit
        val p=prefs(c)
        return choose(limit) { t -> val k="$sha-$t";if(p.contains(k)) p.getLong(k,0L) else null }
    }
    fun record(c:Context?,sha:String,threads:Int,nanos:Long,windows:Int,healthyAtStart:Boolean) {
        if(c==null || !healthyAtStart || cap(c)<4 || windows<2 || nanos<=0 || threads !in 1..4)return
        val p=prefs(c);val k="$sha-$threads";val measured=(nanos/windows).coerceAtLeast(1L)
        val previous=p.getLong(k,measured)
        p.edit().putLong(k,previous/2+measured/2+(previous%2+measured%2)/2).apply()
    }
    fun learningAllowed(c:Context?):Boolean = c!=null && cap(c)==4
    fun eligible(c:Context?):Boolean = c!=null && cacheAllowed(c) && SwRuntimePolicy.experimental(c) &&
        android.os.Build.SUPPORTED_ABIS.firstOrNull()=="arm64-v8a" &&
        runCatching { OrtEnvironment.getAvailableProviders().contains(OrtProvider.NNAPI) }.getOrDefault(false)
    fun key(model:RoformerEngine.Model,threads:Int,nnapi:Boolean):SwSessionPool.Key {
        val f=model.file
        return SwSessionPool.Key(f.canonicalPath,f.length(),f.lastModified(),threads,true,"OTHER:"+model.sha,nnapi)
    }
    fun create(model:RoformerEngine.Model,threads:Int,nnapi:Boolean):SwSessionPool.Holder {
        val key=key(model,threads,nnapi)
        val opts=OrtSession.SessionOptions()
        try {
            RoformerSessionOptions.configure(opts,threads)
            if(nnapi) opts.addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED))
            return SwSessionPool.Holder(key,opts,OrtEnvironment.getEnvironment().createSession(model.file.absolutePath,opts))
        } catch(t:Throwable) { opts.close();throw t }
    }

    /** Per-job direct input and CPU pinned output. No shared mutable tensors. */
    class MaskBuffers(spec:RoformerSpectral.Spec,nnapi:Boolean):AutoCloseable {
        private val shape=longArrayOf(1,spec.frames.toLong(),spec.width.toLong())
        private val count=Math.multiplyExact(spec.frames,spec.width)
        private fun direct():FloatBuffer=ByteBuffer.allocateDirect(Math.multiplyExact(count,4)).order(ByteOrder.nativeOrder()).asFloatBuffer()
        private val inputBuffer=direct()
        private val env=OrtEnvironment.getEnvironment()
        private val input=OnnxTensor.createTensor(env,inputBuffer,shape)
        private val outputBuffer:FloatBuffer?
        private val output:OnnxTensor?
        init {
            try {
                outputBuffer=if(nnapi)null else direct()
                output=outputBuffer?.let { OnnxTensor.createTensor(env,it,shape) }
            } catch(t:Throwable) { input.close();throw t }
        }
        fun run(session:OrtSession,spectral:FloatArray,mask:FloatArray,cancelled:()->Boolean) {
            require(spectral.size==count && mask.size==count)
            inputBuffer.clear();inputBuffer.put(spectral);inputBuffer.flip()
            val pinned=output?.let { mapOf<String,OnnxValue>("mask" to it) }.orEmpty()
            CancellableOrt.run(session,mapOf("spectral" to input),setOf("mask"),cancelled,pinned).use { result ->
                val value=result.get("mask").get() as OnnxTensor
                require(value.info.shape.contentEquals(shape))
                val buffer=outputBuffer?.duplicate()?.apply { clear() } ?: value.floatBuffer
                require(buffer.remaining()==count);buffer.get(mask)
                require(mask.all { it.isFinite() }) { "Non-finite specialist output" }
            }
        }
        override fun close() { try { output?.close() } finally { input.close() } }
    }

    /** A provider is selected only after mask AND reconstructed waveform parity and speed checks.
     * Sessions are created serially. Unsupported operators may still run on ORT CPU. */
    fun probe(model:RoformerEngine.Model,threads:Int,spectral:FloatArray,workspace:RoformerSpectral.Workspace,cancelled:()->Boolean):Boolean {
        SwSessionPool.clear()
        fun run(nnapi:Boolean):Pair<Long,FloatArray> {
            val mask=FloatArray(spectral.size)
            val begin=SystemClock.elapsedRealtimeNanos()
            create(model,threads,nnapi).use { holder ->
                MaskBuffers(model.spec,nnapi).use { it.run(holder.session,spectral,mask,cancelled) }
            }
            return (SystemClock.elapsedRealtimeNanos()-begin) to mask
        }
        return try {
            val (cpuTime,reference)=run(false)
            if(cancelled())throw CancellationException()
            Runtime.getRuntime().gc()
            val (deviceTime,candidate)=run(true)
            val maskError=SwHardwareProbe.relativeL2(reference,candidate)
            val a=RoformerSpectral.reconstruct(spectral,reference,model.spec,workspace=workspace,native=true)
            val b=RoformerSpectral.reconstruct(spectral,candidate,model.spec,workspace=workspace,native=true)
            val waveError=SwHardwareProbe.relativeL2(a,b)
            val accepted=acceptProvider(cpuTime,deviceTime,maskError,waveError)
            android.util.Log.i("OtherProvider","target=${model.target} mask_error=$maskError wave_error=$waveError cpu_ns=$cpuTime device_ns=$deviceTime accepted=$accepted")
            accepted
        } catch(e:Exception) {
            if(cancelled() || e is CancellationException)throw CancellationException()
            android.util.Log.w("OtherProvider","Provider unavailable; using CPU",e);false
        }
    }
    internal fun acceptProvider(cpu:Long,device:Long,mask:Double,wave:Double):Boolean =
        cpu>0 && device>0 && device<cpu*0.9 && mask in 0.0..0.001 && wave in 0.0..0.001
}
