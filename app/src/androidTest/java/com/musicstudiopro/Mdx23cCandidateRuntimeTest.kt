package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

@RunWith(AndroidJUnit4::class)
class Mdx23cCandidateRuntimeTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun readGolden(name:String):FloatArray {
        val bytes=context.assets.open("mdx23c-reference/"+name+".f32").use{it.readBytes()}
        val result=FloatArray(bytes.size/4)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(result)
        return result
    }
    private fun model():File=ModelManager(context).bundledDrum()
    private fun compare(actual:FloatArray,expected:FloatArray,tolerance:Double,absolute:Double){
        assertEquals(expected.size,actual.size)
        var err=0.0;var power=0.0
        for(i in actual.indices){
            assertTrue(actual[i].isFinite())
            val d=actual[i].toDouble()-expected[i]
            err+=d*d;power+=expected[i].toDouble()*expected[i]
        }
        val rmse=sqrt(err/actual.size)
        val rms=sqrt(power/actual.size)
        assertTrue("RMSE=$rmse RMS=$rms",rmse<=absolute+tolerance*rms)
    }
    @Test fun goldenSpectralAndSixHeadWaveformParity(){
        val wave=readGolden("wave")
        val spectral=Mdx23cSpectral.encode(wave)
        compare(spectral,readGolden("spectral"),0.0001,0.00001)
        val reference=readGolden("reference_wave")
        val expected=readGolden("onnx_spectral")
        val engine=Mdx23cDrumEngine()
        engine.withSession(model()){env,session->
            engine.predict(env,session,spectral,{false}){s,f->
                val size=Mdx23cSpectral.SIZE
                compare(f,expected.copyOfRange(s*size,(s+1)*size),0.002,0.00002)
                val decoded=Mdx23cSpectral.decode(f)
                compare(decoded,reference.copyOfRange(s*decoded.size,(s+1)*decoded.size),0.02,0.000002)
            }
        }
    }
    @Test fun fourWayOverlapPreservesLengthAndSignal(){
        val engine=Mdx23cDrumEngine()
        val w=Mdx23cDrumEngine.W
        for(frames in listOf(1L,40000L,2L*Mdx23cDrumEngine.BORDER+501)){
            val counts=LongArray(6)
            engine.demix(frames,{false},read={_,_,_->FloatArray(2*w){0.125f}},
                infer={mix,consume->repeat(6){consume(it,mix)}},
                emit={s,block,_,n->
                    assertTrue(block.all{abs(it-0.125f)<1e-6})
                    counts[s]+=n.toLong()
                },progress={done,total->assertTrue(done<=total)})
            assertTrue(counts.all{it==frames})
        }
    }
    @Test fun realCandidateReplacesOnlyDrumsAndReconstructsResidual(){
        val root=File(context.cacheDir,"mdx-candidate-"+java.util.UUID.randomUUID()).apply{check(mkdirs())}
        val frames=40000
        try{
            val base=MultiRoformerEngine.swNames.associateWith{name->
                File(root,name+".wav").apply{
                    DataOutputStream(outputStream().buffered()).use{out->
                        fun i(v:Int)=out.writeInt(Integer.reverseBytes(v))
                        fun s(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
                        out.writeBytes("RIFF");i(36+frames*4);out.writeBytes("WAVEfmt ");i(16);s(1);s(2);i(44100);i(176400);s(4);s(16);out.writeBytes("data");i(frames*4)
                        repeat(frames){n->
                            val sample=if(name=="drums")(2500*sin(2*PI*85*n/44100)*exp(-(n%11025)/1200.0)).toInt() else 0
                            s(sample);s(sample)
                        }
                    }
                }
            }
            val initial=RoformerOnlyPipeline.Output(frames.toLong(),base,emptyMap(),emptyMap(),base)
            assertTrue(initial.valid())
            val progress=mutableListOf<Long>()
            val verification=mutableListOf<Pair<Long,Long>>()
            val result=RoformerOnlyPipeline(context).refineDrums(initial,File(root,"children")){stage,done,total->
                if(stage=="Verifying MDX23C DrumSep model cache"){
                    assertEquals(0L,done)
                    assertEquals(0L,total)
                    verification.add(done to total)
                }else{
                    assertEquals("3/3 MDX23C — Drums only",stage)
                    assertEquals(frames.toLong(),total)
                    assertTrue(done in 0L..total)
                    assertTrue(progress.isEmpty() || done>=progress.last())
                    progress.add(done)
                }
            }
            assertEquals(listOf(0L to 0L),verification)
            assertTrue(progress.size>=2)
            assertEquals(0L,progress.first())
            assertTrue(result.valid())
            assertEquals(Mdx23cDrumEngine.names.toSet(),result.drums.keys)
            assertFalse("drums" in result.active)
            assertEquals(base,result.base)
            assertTrue(base.filterKeys{it!="drums"}.all{result.active[it.key]==it.value})
            assertEquals(frames.toLong(),progress.last())
            val streams=(listOf(base.getValue("drums"))+result.drums.values+result.active.getValue("drums_residual")).map{DataInputStream(it.inputStream().buffered())}
            try {
                streams.forEach{it.skipBytes(44)}
                var nonzero=false
                repeat(frames*2){
                    val original=java.lang.Short.reverseBytes(streams[0].readShort()).toInt()
                    val child=streams.drop(1).map{java.lang.Short.reverseBytes(it.readShort()).toInt()}
                    if(child.dropLast(1).any{it!=0})nonzero=true
                    assertEquals(original,child.sum())
                }
                assertTrue(nonzero)
            }finally{streams.forEach{it.close()}}
        }finally{root.deleteRecursively()}
    }
}
