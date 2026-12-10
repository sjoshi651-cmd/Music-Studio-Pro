package com.musicstudiopro

import ai.onnxruntime.*
import ai.onnxruntime.providers.NNAPIFlags
import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.util.EnumSet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/** Fixed four in normal conditions; measured tuning only within a stable reduced cap. */
internal object CpuThreadTuning {
    fun choose(limit:Int,measurement:(Int)->Long?):Int {
        require(limit in 1..4)
        if(limit==4 || limit==1)return limit
        val candidates=(limit downTo 1).toList()
        return candidates.firstOrNull { (measurement(it) ?: 0L)<=0L }
            ?: candidates.minBy { measurement(it) ?: Long.MAX_VALUE }
    }
    fun select(context:Context,key:String,limit:Int):Int {
        val p=context.getSharedPreferences("cpu-constrained-tuning-v117",Context.MODE_PRIVATE)
        return choose(limit) { t -> p.getLong("$key-$limit-$t",0L) }
    }
    fun record(context:Context,key:String,limit:Int,threads:Int,nanos:Long,windows:Int) {
        if(limit !in 2..3 || threads !in 1..limit || nanos<=0 || windows<2)return
        val p=context.getSharedPreferences("cpu-constrained-tuning-v117",Context.MODE_PRIVATE)
        val k="$key-$limit-$threads";val measured=(nanos/windows).coerceAtLeast(1L)
        val previous=p.getLong(k,measured)
        p.edit().putLong(k,previous/2+measured/2+(previous%2+measured%2)/2).apply()
    }
}

/** SW requests four threads when safe; keeps the existing low-RAM profile. */
internal object SwRuntimePolicy {
    private const val PREFS="sw-runtime-v117"
    private fun prefs(context:Context)=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
    fun memory(context:Context)=ActivityManager.MemoryInfo().also {
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
    }
    fun warmCacheAllowed(context:Context):Boolean {
        val m=memory(context)
        return m.totalMem>=7L*1024*1024*1024 && m.availMem>=2500L*1024*1024 && !m.lowMemory
    }
    fun graphAllowed(context:Context)=memory(context).let { it.totalMem>=5500L*1024*1024 && !it.lowMemory }
    private fun hot(context:Context)=context.getSystemService(PowerManager::class.java).currentThermalStatus>=PowerManager.THERMAL_STATUS_MODERATE
    internal fun threadLimit(cores:Int,total:Long,available:Long,low:Boolean,hot:Boolean):Int {
        val max=cores.coerceIn(1,4)
        val mib=1024L*1024
        // Keep the existing low-RAM profile at no more than two threads.
        if(low || hot || total<5500*mib || available<1800*mib)return minOf(2,max)
        return max
    }
    fun threads(context:Context?):Int {
        val cores=Runtime.getRuntime().availableProcessors()
        if(context==null)return cores.coerceIn(1,4)
        val m=memory(context)
        val thermal=hot(context)
        val limit=threadLimit(cores,m.totalMem,m.availMem,m.lowMemory,thermal)
        return if(tuningAllowed(m.totalMem,m.availMem,m.lowMemory,thermal,limit))
            CpuThreadTuning.select(context,"sw",limit) else limit
    }
    internal fun tuningAllowed(total:Long,available:Long,low:Boolean,hot:Boolean,limit:Int):Boolean =
        OtherRuntime.sixGbClass(total) && total>=5500L*1024*1024 &&
            available>=900L*1024*1024 && !low && !hot && limit in 2..3
    fun tuningLimit(context:Context?):Int {
        if(context==null)return 0
        val m=memory(context);val thermal=hot(context)
        val limit=threadLimit(Runtime.getRuntime().availableProcessors(),m.totalMem,m.availMem,m.lowMemory,thermal)
        return if(tuningAllowed(m.totalMem,m.availMem,m.lowMemory,thermal,limit))limit else 0
    }
    fun record(context:Context?,startLimit:Int,threads:Int,nanos:Long,windows:Int) {
        if(context!=null && startLimit in 2..3 && tuningLimit(context)==startLimit)
            CpuThreadTuning.record(context,"sw",startLimit,threads,nanos,windows)
    }
    fun experimental(context:Context)=prefs(context).getBoolean("experimental-nnapi",false)
    fun setExperimental(context:Context,enabled:Boolean)=prefs(context).edit().putBoolean("experimental-nnapi",enabled).apply()
    fun canProbe(context:Context?):Boolean = context!=null && experimental(context) &&
        android.os.Build.SUPPORTED_ABIS.firstOrNull()=="arm64-v8a" && warmCacheAllowed(context) &&
        runCatching { OrtEnvironment.getAvailableProviders().contains(OrtProvider.NNAPI) }.getOrDefault(false)
}

/** One bounded idle CPU session only; no simultaneous sessions during provider probes. */
internal object SwSessionPool {
    internal data class Key(val path:String,val bytes:Long,val modified:Long,val threads:Int,val graph:Boolean,val profile:String,val nnapi:Boolean)
    internal class Holder(val key:Key,val options:OrtSession.SessionOptions,val session:OrtSession):AutoCloseable {
        override fun close() { try { session.close() } finally { options.close() } }
    }
    private val expiry=Executors.newSingleThreadScheduledExecutor { r -> Thread(r,"sw-session-expiry").apply { isDaemon=true } }
    private var idle:Holder?=null
    private var generation=0L
    @Synchronized fun clear() {
        generation++
        idle?.let { runCatching { it.close() } };idle=null
    }
    fun clearOnWorker() { expiry.execute { clear() } }
    @Synchronized fun retainOnlyPath(path:String) { if(idle?.key?.path != path) clear() }
    @Synchronized fun clearOther() { if(idle?.key?.profile?.startsWith("OTHER:")==true) clear() }
    @Synchronized fun retainOnlyOther() { if(idle?.key?.profile?.startsWith("OTHER:") != true) clear() }
    @Synchronized fun acquire(key:Key,create:()->Holder):Holder {
        val old=idle
        if(old!=null && old.key==key) {
            idle=null;generation++
            android.util.Log.i("SWSession","Reused verified CPU session")
            return old
        }
        clear()
        return create()
    }
    @Synchronized fun release(holder:Holder,keep:Boolean) {
        clear()
        if(!keep || holder.key.nnapi) { holder.close();return }
        idle=holder
        val token=++generation
        expiry.schedule({ synchronized(this) { if(token==generation) clear() } },10,TimeUnit.SECONDS)
    }
    fun create(model:MultiRoformerEngine.Model,profile:MultiRoformerEngine.RuntimeProfile,
        threads:Int,graph:Boolean,nnapi:Boolean):Holder {
        val f=model.graph
        val key=Key(f.canonicalPath,f.length(),f.lastModified(),threads,graph,profile.name,nnapi)
        val opts=OrtSession.SessionOptions()
        try {
            profile.configure(opts,threads,graph)
            if(nnapi) opts.addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED)) // no FP16 flag
            return Holder(key,opts,OrtEnvironment.getEnvironment().createSession(f.absolutePath,opts))
        } catch(t:Throwable) { opts.close();throw t }
    }
    fun key(model:MultiRoformerEngine.Model,profile:MultiRoformerEngine.RuntimeProfile,threads:Int,graph:Boolean,nnapi:Boolean):Key {
        val f=model.graph
        return Key(f.canonicalPath,f.length(),f.lastModified(),threads,graph,profile.name,nnapi)
    }
}

/** Experimental NNAPI: CPU reference and candidate are executed serially on the identical input.
 * A faster, numerically matching provider candidate may be used for this job only.
 * NNAPI can partition unsupported operators onto ORT CPU; it is not proof of GPU/NPU usage.
 */
internal object SwHardwareProbe {
    fun eligible(context:Context?)=SwRuntimePolicy.canProbe(context)
    fun select(model:MultiRoformerEngine.Model,profile:MultiRoformerEngine.RuntimeProfile,
               threads:Int,graph:Boolean,spectral:FloatArray,cancelled:()->Boolean):Boolean {
        SwSessionPool.clear()
        val shape=longArrayOf(1,model.spec.frames.toLong(),model.spec.width.toLong())
        val env=OrtEnvironment.getEnvironment()
        fun run(nnapi:Boolean):Pair<Long,List<FloatArray>> {
            val begin=SystemClock.elapsedRealtimeNanos()
            val masks=SwSessionPool.create(model,profile,threads,graph,nnapi).use { h ->
                OnnxTensor.createTensor(env,java.nio.FloatBuffer.wrap(spectral),shape).use { input ->
                    CancellableOrt.run(h.session,mapOf("spectral" to input),model.outputs.toSet(),cancelled).use { result ->
                        model.outputs.map { name ->
                            val tensor=result.get(name).get() as OnnxTensor
                            require(tensor.info.shape.contentEquals(shape))
                            val b=tensor.floatBuffer
                            FloatArray(b.remaining()).also { b.get(it) }
                        }
                    }
                }
            }
            return (SystemClock.elapsedRealtimeNanos()-begin) to masks
        }
        return try {
            val (cpuTime,reference)=run(false)
            if(cancelled()) throw java.util.concurrent.CancellationException()
            Runtime.getRuntime().gc()
            val (deviceTime,candidate)=run(true)
            val parity=reference.zip(candidate).all { (a,b) -> relativeL2(a,b)<=0.001 }
            val accepted=parity && deviceTime.toDouble()<cpuTime*0.9
            android.util.Log.i("SWProvider","NNAPI probe: parity=$parity cpu_ns=$cpuTime candidate_ns=$deviceTime accepted=$accepted")
            accepted
        } catch(e:Exception) {
            if(cancelled() || e is java.util.concurrent.CancellationException) throw java.util.concurrent.CancellationException()
            android.util.Log.w("SWProvider","NNAPI probe unavailable; use verified CPU",e)
            false
        }
    }
    internal fun relativeL2(a:FloatArray,b:FloatArray):Double {
        if(a.size!=b.size)return Double.POSITIVE_INFINITY
        var e=0.0;var p=0.0
        for(i in a.indices) {
            if(!a[i].isFinite()||!b[i].isFinite())return Double.POSITIVE_INFINITY
            val d=a[i].toDouble()-b[i];e+=d*d;p+=a[i].toDouble()*a[i]
        }
        return sqrt(e/maxOf(p,1e-24))
    }
}
