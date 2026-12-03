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
            val spectral=RoformerSpectral.encode(floats("input"),s)
            compare("STFT",spectral,floats("spectral"))
            val shape=longArrayOf(1,s.frames.toLong(),s.width.toLong())
            val env=OrtEnvironment.getEnvironment()
            val mask=OrtSession.SessionOptions().use{opts->
                opts.setIntraOpNumThreads(1);opts.setInterOpNumThreads(1)
                opts.setMemoryPatternOptimization(false);opts.setCPUArenaAllocator(false)
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
                env.createSession(model.file.absolutePath,opts).use{session->
                    OnnxTensor.createTensor(env,FloatBuffer.wrap(spectral),shape).use{tensor->
                        session.run(mapOf("spectral" to tensor)).use{result->
                            val value=result.get("mask").get() as OnnxTensor
                            check(value.info.shape.contentEquals(shape))
                            val buffer=value.floatBuffer
                            FloatArray(buffer.remaining()).also{buffer.get(it)}
                        }
                    }
                }
            }
            compare("ONNX mask",mask,floats("mask"))
            compare("Waveform",RoformerSpectral.reconstruct(spectral,mask,s),floats("waveform"))
        }finally{dir.deleteRecursively()}
    }
}
