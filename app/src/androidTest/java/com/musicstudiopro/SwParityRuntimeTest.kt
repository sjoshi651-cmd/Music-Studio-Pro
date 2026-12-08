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
        val profile=MultiRoformerEngine.RuntimeProfile.valueOf(args.getString("swProfile") ?: "OPTIMIZED")
        val benchmark=args.getString("swBenchmark")=="true"
        if(benchmark) check(profile.threads()==profile.maxThreads) { "Expected ${profile.maxThreads} available CPU threads, got ${profile.threads()}" }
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
        val spectral=RoformerSpectral.encode(floats("input"),s)
        compare("STFT",spectral,floats("spectral"))
        val shape=longArrayOf(1,s.frames.toLong(),s.width.toLong())
        val env=OrtEnvironment.getEnvironment()
        OrtSession.SessionOptions().use { opts ->
            profile.configure(opts)
            env.createSession(model.graph.absolutePath,opts).use { session ->
                check(session.inputNames==setOf("spectral") && session.outputNames==model.outputs.toSet())
                OnnxTensor.createTensor(env,FloatBuffer.wrap(spectral),shape).use { tensor ->
                    session.run(mapOf("spectral" to tensor)).use { result ->
                        for(i in model.stems.indices) {
                            val name=model.stems[i]
                            val value=result.get(model.outputs[i]).get() as OnnxTensor
                            check(value.info.shape.contentEquals(shape))
                            val b=value.floatBuffer
                            val mask=FloatArray(b.remaining()).also { b.get(it) }
                            compare(name+" mask",mask,floats(name+"-mask"))
                            compare(name+" waveform",RoformerSpectral.reconstruct(spectral,mask,s),floats(name+"-waveform"))
                        }
                    }
                }
            }
        }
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
