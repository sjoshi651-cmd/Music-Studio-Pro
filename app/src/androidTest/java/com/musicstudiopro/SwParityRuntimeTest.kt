package com.musicstudiopro

import android.content.Context
import ai.onnxruntime.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.DataOutputStream
import kotlin.math.roundToInt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.sqrt
import org.json.JSONObject

@RunWith(AndroidJUnit4::class)
class SwParityRuntimeTest {
    companion object {
        internal fun candidate(context:Context):MultiRoformerEngine.Model {
            val root=File(context.filesDir,"ai-models/multi-roformer/sw")
            val manifest=BundledAssetCache.get(context,"models/sw/manifest.json",File(root,"manifest.json"))
            val digest=MessageDigest.getInstance("SHA-256").digest(manifest.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
            val entries=JSONObject(manifest.readText()).getJSONObject("files")
            for(name in entries.keys()) {
                require(name.matches(Regex("[A-Za-z0-9_.-]+")) && name!="." && name!="..")
                BundledAssetCache.get(context,"models/sw/"+name,File(root,name))
            }
            return MultiRoformerEngine().readCandidate(root,digest)
        }
    }

    @Test fun sixOutputParity() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val model=candidate(context)
        val args=InstrumentationRegistry.getArguments()
        val profile=MultiRoformerEngine.RuntimeProfile.valueOf(args.getString("swProfile") ?: "ADVANCED")
        val benchmark=args.getString("swBenchmark")=="true"
        if(benchmark) check(profile.threads()==profile.maxThreads) { "Expected ${profile.maxThreads} available CPU threads, got ${profile.threads()}" }
        val advanced=profile==MultiRoformerEngine.RuntimeProfile.ADVANCED
        if(advanced) check(NativeAudioDsp.available) { "Native DSP library missing" }
        val s=model.spec
        check(s.samples==176400) // 4-second mobile window; exact checkpoint parity required
        fun floats(name:String):FloatArray {
            val b=ByteBuffer.wrap(context.assets.open("sw-reference/"+name+".f32").use { it.readBytes() })
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return FloatArray(b.remaining()).also { b.get(it) }
        }
        fun compare(name:String,actual:FloatArray,expected:FloatArray) {
            check(actual.size==expected.size)
            var error=0.0;var power=0.0
            for(i in actual.indices) {
                check(actual[i].isFinite() && expected[i].isFinite())
                val d=actual[i].toDouble()-expected[i];error+=d*d
                val e=expected[i].toDouble();power+=e*e
            }
            val relative=sqrt(error/maxOf(power,1e-24))
            println("SW PARITY $name relative L2=$relative")
            android.util.Log.i("SwParity","$name relative L2=$relative")
            check(relative.isFinite() && relative in 0.0..0.001) { "$name parity failed: $relative" }
        }
        val workspace=if(advanced) RoformerSpectral.Workspace(s) else null
        val spectral=RoformerSpectral.encode(floats("input"),s,workspace=workspace,native=advanced)
        compare("STFT",spectral,floats("spectral"))
        val shape=longArrayOf(1,s.frames.toLong(),s.width.toLong())
        val env=OrtEnvironment.getEnvironment()
        val holder=SwSessionPool.create(model,profile,profile.threads(),profile.graphOptimization,false)
        var released=false
        try {
            val session=holder.session
            check(session.inputNames==setOf("spectral") && session.outputNames==model.outputs.toSet())
            val input=ByteBuffer.allocateDirect(spectral.size*4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(spectral);flip() }
            OnnxTensor.createTensor(env,input,shape).use { tensor ->
                val buffers=linkedMapOf<String,FloatBuffer>()
                val pinned=linkedMapOf<String,OnnxTensor>()
                try {
                    if(advanced) for(name in model.outputs) {
                        val b=ByteBuffer.allocateDirect(spectral.size*4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                        buffers[name]=b;pinned[name]=OnnxTensor.createTensor(env,b,shape)
                    }
                    CancellableOrt.run(session,mapOf("spectral" to tensor),model.outputs.toSet(),{false},pinned).use { result ->
                        for(i in model.stems.indices) {
                            val name=model.stems[i]
                            val value=result.get(model.outputs[i]).get() as OnnxTensor
                            check(value.info.shape.contentEquals(shape))
                            val b=buffers[model.outputs[i]]?.duplicate()?.apply { clear() } ?: value.floatBuffer
                            val mask=FloatArray(b.remaining()).also { b.get(it) }
                            compare(name+" mask",mask,floats(name+"-mask"))
                            compare(name+" waveform",RoformerSpectral.reconstruct(spectral,mask,s,workspace=workspace,native=advanced),floats(name+"-waveform"))
                        }
                    }
                } finally { pinned.values.forEach { it.close() } }
            }
            if(advanced) {
                // Verify genuine reuse of the same verified session without opening a second one.
                SwSessionPool.release(holder,true);released=true
                SwSessionPool.acquire(holder.key) { error("Expected warm session reuse") }.use {
                    check(it===holder)
                }
                android.util.Log.i("SWSession","SESSION_REUSE PASS")
            }
        } finally { if(!released) holder.close();SwSessionPool.clear() }
        if(benchmark) {
            val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"sw-benchmark-").toFile()
            try {
                val frames=220500
                val audio=floats("input")
                val input=File(root,"benchmark.wav")
                DataOutputStream(input.outputStream().buffered()).use { out ->
                    fun i(v:Int)=out.writeInt(Integer.reverseBytes(v))
                    fun sh(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
                    out.writeBytes("RIFF");i(36+frames*4);out.writeBytes("WAVEfmt ")
                    i(16);sh(1);sh(2);i(44100);i(176400);sh(4);sh(16);out.writeBytes("data");i(frames*4)
                    repeat(frames){n->
                        for(ch in 0..1) sh((audio[ch*s.samples+n%s.samples].coerceIn(-1f,1f)*32767).roundToInt())
                    }
                }
                // Same two-window input and same six outputs for every isolated profile.
                repeat(2) { trial ->
                    Runtime.getRuntime().gc()
                    val before=android.os.SystemClock.elapsedRealtime()
                    val result=MultiRoformerEngine(profile).separate(model,input,File(root,"trial-"+trial))
                    val elapsed=android.os.SystemClock.elapsedRealtime()-before
                    check(result.keys==MultiRoformerEngine.swNames.toSet())
                    check(result.values.all { com.musicstudiopro.replacement.AlignedWav.valid(it,44100,frames.toLong()) })
                    val msg="profile=${profile.name} threads=${profile.threads()} trial=${trial+1} elapsed_ms=$elapsed audio_ms=5000"
                    android.util.Log.i("SWBenchmark",msg)
                    println("SW BENCH $msg")
                    result.values.forEach { check(it.delete()) }
                    check(File(root,"trial-"+trial).delete())
                }
            } finally { root.deleteRecursively() }
        }
    }
}
