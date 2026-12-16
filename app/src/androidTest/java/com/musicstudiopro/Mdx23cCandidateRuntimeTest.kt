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
    private fun readGolden(name:String,offset:Int,count:Int):FloatArray {
        val result=FloatArray(count)
        context.assets.open("mdx23c-5stem-reference/"+name+".f32").use{input->
            var remaining=offset.toLong()*4
            while(remaining>0){
                val skipped=input.skip(remaining)
                if(skipped>0)remaining-=skipped else {require(input.read()!=-1);remaining--}
            }
            val raw=ByteArray(65536)
            val data=DataInputStream(input)
            var position=0
            while(position<count){
                val n=minOf(raw.size/4,count-position)
                data.readFully(raw,0,n*4)
                ByteBuffer.wrap(raw,0,n*4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(result,position,n)
                position+=n
            }
        }
        return result
    }
    private fun model():File=ModelManager(context).bundledDrum()
    private fun memoryEvidence(stage:String) {
        val status=File("/proc/self/status").readLines().filter{it.startsWith("VmHWM:") || it.startsWith("VmRSS:")}
        val info=android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(info)
        android.util.Log.i("FiveStemMemory",stage+" "+status.joinToString(" ")+" pssKiB="+info.totalPss+" javaMaxBytes="+Runtime.getRuntime().maxMemory())
    }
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
    @Test fun goldenSpectralAndFiveHeadWaveformParity(){
        memoryEvidence("before")
        val wave=readGolden("wave",0,2*FiveStemSpectral.LENGTH)
        val spectral=FiveStemSpectral.encode(wave)
        compare(spectral,readGolden("spectral",0,FiveStemSpectral.SIZE),0.0001,0.00001)
        val engine=FiveStemDrumEngine()
        engine.withSession(model()){env,session->
            engine.predict(env,session,spectral,{false}){s,f->
                val size=FiveStemSpectral.SIZE
                compare(f,readGolden("onnx_spectral",s*size,size),0.002,0.00002)
                val decoded=FiveStemSpectral.decode(f)
                compare(decoded,readGolden("reference_wave",s*decoded.size,decoded.size),0.001,0.000002)
                memoryEvidence("head-"+s)
            }
        }
    }
    @Test fun cancellationPreservesParentAndRemovesCandidateDirectory(){
        val root=File(context.cacheDir,"five-stem-cancel-"+java.util.UUID.randomUUID()).apply{check(mkdirs())}
        try {
            val parent=File(root,"parent.wav")
            DataOutputStream(parent.outputStream()).use{out->
                fun i(v:Int)=out.writeInt(Integer.reverseBytes(v))
                fun s(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
                out.writeBytes("RIFF");i(40);out.writeBytes("WAVEfmt ");i(16);s(1);s(2);i(44100);i(176400);s(4);s(16);out.writeBytes("data");i(4);s(0);s(0)
            }
            val original=parent.readBytes()
            val target=File(root,"cancelled")
            assertTrue(runCatching{FiveStemDrumEngine().separate(model(),parent,target,{true})}.isFailure)
            assertArrayEquals(original,parent.readBytes())
            assertFalse(target.exists())
        }finally{root.deleteRecursively()}
    }
    @Test fun fourWayOverlapPreservesLengthAndSignal(){
        val engine=FiveStemDrumEngine()
        val w=FiveStemDrumEngine.W
        for(frames in listOf(1L,40000L,2L*FiveStemDrumEngine.BORDER+501)){
            val counts=LongArray(5)
            engine.demix(frames,{false},read={_,_,_->FloatArray(2*w){0.125f}},
                infer={mix,consume->repeat(5){consume(it,mix)}},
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
                    assertEquals(0L,done);assertEquals(0L,total)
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
            assertEquals(frames.toLong(),progress.last())
            assertTrue(result.valid())
            assertEquals(FiveStemDrumEngine.names.toSet(),result.drums.keys)
            assertFalse("drums" in result.active)
            assertEquals(base,result.base)
            assertTrue(base.filterKeys{it!="drums"}.all{result.active[it.key]==it.value})
            val reset=result.resetRefinement("drums")
            assertTrue(reset.valid())
            assertEquals(base,reset.active)
            assertTrue(result.drums.values.all{it.isFile})
            memoryEvidence("after production separation")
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
