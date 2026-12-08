package com.musicstudiopro

import android.content.Context
import ai.onnxruntime.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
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
            opts.setIntraOpNumThreads(MultiRoformerEngine.inferenceThreads());opts.setInterOpNumThreads(1)
            opts.setMemoryPatternOptimization(false);opts.setCPUArenaAllocator(false)
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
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
    }
}
