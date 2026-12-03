package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*
import kotlin.math.*

@RunWith(AndroidJUnit4::class)
class DrumSepRuntimeTest {
    @Test fun spectralInteriorRoundTrip() {
        val w=DrumSepSpectral.LENGTH
        val mix=FloatArray(2*w){n -> (0.2*sin(2*PI*(if(n<w)440 else 330)*(n%w)/44100)).toFloat()}
        val recovered=DrumSepSpectral.decode(DrumSepSpectral.encode(mix))
        var error=0.0
        var power=0.0
        for(c in 0..1)for(i in 4096 until w-4096){
            val n=c*w+i
            error+=(recovered[n]-mix[n]).toDouble().pow(2)
            power+=mix[n].toDouble().pow(2)
        }
        assertTrue("Interior spectral SNR",10*log10(power/max(error,1e-30))>60)
    }
    @Test fun multiWindowInference() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val model=context.assets.open("models/drumsep_test.onnx").use { ModelManager(context).installDrum(it) }
        val input=File.createTempFile("drum-input",".wav",context.cacheDir)
        val dir=File(context.cacheDir,"drum-"+java.util.UUID.randomUUID())
        val frames=DrumSepEngine.W+4096
        try {
            DataOutputStream(input.outputStream().buffered()).use { out ->
                fun i(v:Int)=out.writeInt(Integer.reverseBytes(v))
                fun s(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
                out.writeBytes("RIFF");i(36+frames*4);out.writeBytes("WAVEfmt ");i(16);s(1);s(2);i(44100);i(176400);s(4);s(16);out.writeBytes("data");i(frames*4)
                repeat(frames){n ->
                    val v=(10000*sin(2*PI*80*n/44100)*exp(-(n%22050)/1800.0)).toInt()
                    s(v);s(v)
                }
            }
            val progress=mutableListOf<Long>()
            val result=DrumSepEngine().separate(model,input,dir,progress={done,total -> assertEquals(frames.toLong(),total);progress.add(done)})
            assertEquals(DrumSepEngine.names.toSet(),result.keys)
            assertEquals(2,progress.size)
            assertEquals(frames.toLong(),progress.last())
            assertTrue(result.values.all{it.length()==44L+frames*4L})
            assertTrue(result.values.any{file -> RandomAccessFile(file,"r").use{f -> f.seek(44);var nonzero=false;while(f.filePointer<f.length()&&!nonzero)nonzero=f.readShort()!=0.toShort();nonzero}})
        } finally {input.delete();dir.deleteRecursively()}
    }
}
