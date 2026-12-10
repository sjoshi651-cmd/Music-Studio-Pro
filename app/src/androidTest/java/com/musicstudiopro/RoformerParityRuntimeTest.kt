package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ai.onnxruntime.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.sqrt

@RunWith(AndroidJUnit4::class)
class RoformerParityRuntimeTest {
    @Test fun productionParity(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(context.cacheDir,"roformer-parity").apply{mkdirs()}
        try{
            val target=InstrumentationRegistry.getArguments().getString("roformerTarget") ?: "wind"
            val modelName="$target-production.onnx"
            for(name in listOf(modelName,"model-manifest.json","input.f32","spectral.f32","mask.f32","waveform.f32")){
                context.assets.open("roformer-test/"+name).use{input->File(dir,name).outputStream().use{input.copyTo(it)}}
            }
            val model=RoformerEngine.Model.read(File(dir,modelName),File(dir,"model-manifest.json"))
            ModelManager.verifyDigest(model.file,model.sha)
            val s=model.spec
            check(s.samples>44100 && !model.diagnostic)
            check(model.target==target)
            fun floats(name:String):FloatArray{
                val b=ByteBuffer.wrap(File(dir,name+".f32").readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                return FloatArray(b.remaining()).also{b.get(it)}
            }
            fun compare(name:String,actual:FloatArray,expected:FloatArray){
                check(actual.size==expected.size)
                var error=0.0;var power=0.0
                for(i in actual.indices){
                    check(actual[i].isFinite() && expected[i].isFinite())
                    val d=actual[i].toDouble()-expected[i];error+=d*d
                    val e=expected[i].toDouble();power+=e*e
                }
                val relative=sqrt(error/maxOf(power,1e-24))
                android.util.Log.i("RoformerParity","$target $name relative L2=$relative")
                println("PARITY $target $name relative L2=$relative")
                check(relative<0.001){"$name parity failed: $relative"}
            }
            check(NativeAudioDsp.available)
            val workspace=RoformerSpectral.Workspace(s)
            val spectral=RoformerSpectral.encode(floats("input"),s,workspace=workspace,native=true)
            compare("STFT",spectral,floats("spectral"))
            val threads=OtherRuntime.threads(context,model.sha)
            val mask=FloatArray(spectral.size)
            val key=OtherRuntime.key(model,threads,false)
            val holder=SwSessionPool.acquire(key) { OtherRuntime.create(model,threads,false) }
            try {
                OtherRuntime.MaskBuffers(s,false).use { buffers ->
                    buffers.run(holder.session,spectral,mask) { false }
                    compare("ONNX mask",mask,floats("mask"))
                    compare("Waveform",RoformerSpectral.reconstruct(spectral,mask,s,workspace=workspace,native=true),floats("waveform"))
                    // Reuse both tensors on a second input, then restore original spectral input.
                    val zero=FloatArray(spectral.size)
                    buffers.run(holder.session,zero,mask) { false }
                    buffers.run(holder.session,spectral,mask) { false }
                }
                // Exercise the shared idle slot explicitly even on the 6GB test emulator.
                SwSessionPool.release(holder,true)
                val reused=SwSessionPool.acquire(key) { error("Verified specialist session was not reused") }
                check(reused === holder)
                SwSessionPool.release(reused,false)
                android.util.Log.i("OtherRuntime","OTHER_SESSION_REUSE PASS")
            } finally { SwSessionPool.clear() }
            compare("ONNX mask",mask,floats("mask"))
            compare("Waveform",RoformerSpectral.reconstruct(spectral,mask,s,workspace=workspace,native=true),floats("waveform"))
        }finally{dir.deleteRecursively()}
    }
}
