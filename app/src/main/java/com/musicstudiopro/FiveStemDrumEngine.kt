package com.musicstudiopro

import ai.onnxruntime.*
import com.musicstudiopro.replacement.AlignedWav
import java.io.*
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/** Candidate five-head MDX23C spectral ONNX engine. No network and no legacy fallback. */
internal class FiveStemDrumEngine {
    companion object {
        const val SHA="05b3c473f5d2fcf25da1ab871b6edf1443bd02fe845bb0dcd543860b66810034"
        const val BYTES=437696663L
        const val ASSET="models/mdx23c-5stem-drumsep-fp32.onnx"
        val names=listOf("kick","snare","toms","hh","cymbals")
        const val W=FiveStemSpectral.LENGTH
        const val STEP=W/4
        const val BORDER=W-STEP
        const val FADE=W/10
        fun weight(i:Int,first:Boolean,last:Boolean):Float = when {
            i<FADE && !first -> i.toFloat()/(FADE-1)
            i>=W-FADE && !last -> (W-1-i).toFloat()/(FADE-1)
            else -> 1f
        }
    }
    internal fun <T> withSession(model:File,work:(OrtEnvironment,OrtSession)->T):T {
        require(model.length()==BYTES){"MDX23C model size mismatch"}
        ModelManager.verifyDigest(model,SHA)
        val env=OrtEnvironment.getEnvironment()
        return OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            options.setInterOpNumThreads(1)
            options.setMemoryPatternOptimization(false)
            options.setCPUArenaAllocator(false)
            env.createSession(model.absolutePath,options).use { session ->
                require(session.inputNames==setOf("spectral") && session.outputNames==setOf("separated_spectral"))
                fun checkShape(info:NodeInfo,shape:LongArray){
                    val tensor=info.info as TensorInfo
                    require(tensor.shape.contentEquals(shape) && tensor.type==OnnxJavaType.FLOAT)
                }
                checkShape(session.inputInfo.getValue("spectral"),longArrayOf(1,4,1024,1024))
                checkShape(session.outputInfo.getValue("separated_spectral"),longArrayOf(1,5,4,1024,1024))
                work(env,session)
            }
        }
    }
    internal fun predict(env:OrtEnvironment,session:OrtSession,spectral:FloatArray,cancelled:()->Boolean,
                         consume:(Int,FloatArray)->Unit) {
        require(spectral.size==FiveStemSpectral.SIZE)
        OnnxTensor.createTensor(env,FloatBuffer.wrap(spectral),longArrayOf(1,4,1024,1024)).use { input ->
            CancellableOrt.run(session,mapOf("spectral" to input),session.outputNames,cancelled).use { result ->
                val data=(result.get("separated_spectral").get() as OnnxTensor).floatBuffer
                require(data.remaining()==names.size*FiveStemSpectral.SIZE)
                for(s in names.indices){
                    check(!cancelled()){"Cancelled"}
                    val f=FloatArray(FiveStemSpectral.SIZE);data.get(f)
                    require(f.all{it.isFinite()})
                    consume(s,f)
                }
            }
        }
    }
    /** Fixed-size circular accumulation, equivalent to upstream overlap weighted division. */
    internal fun demix(frames:Long,cancelled:()->Boolean,
                       read:(Long,Int,Long)->FloatArray,
                       infer:(FloatArray,(Int,FloatArray)->Unit)->Unit,
                       emit:(Int,FloatArray,Int,Int)->Unit,
                       progress:(Long,Long)->Unit) {
        val border=if(frames>2L*BORDER)BORDER.toLong() else 0L
        val padded=frames+2*border
        val sum=Array(names.size){FloatArray(2*W)}
        val count=FloatArray(W)
        var start=0L
        var emitted=0L
        while(start<padded){
            check(!cancelled()){"Cancelled"}
            val length=minOf(W.toLong(),padded-start).toInt()
            val mix=read(start,length,border)
            require(mix.size==2*W)
            val first=start==0L
            val last=start+STEP>=padded
            val offset=(start%W).toInt()
            for(i in 0 until length)count[(offset+i)%W]+=weight(i,first,last)
            val received=BooleanArray(names.size)
            infer(mix){s,wave->
                require(s in names.indices && !received[s] && wave.size==2*W)
                received[s]=true
                for(c in 0..1)for(i in 0 until length){
                    val value=wave[c*W+i];require(value.isFinite())
                    sum[s][c*W+(offset+i)%W]+=value*weight(i,first,last)
                }
            }
            require(received.all{it})
            val n=minOf(STEP,length)
            val begin=maxOf(start,border)
            val end=minOf(start+n,border+frames)
            val valid=(end-begin).coerceAtLeast(0).toInt()
            if(valid>0){
                val base=(begin-start).toInt()
                for(s in names.indices){
                    val block=FloatArray(2*valid)
                    for(c in 0..1)for(i in 0 until valid){
                        val index=(offset+base+i)%W
                        require(count[index]>0)
                        block[c*valid+i]=sum[s][c*W+index]/count[index]
                    }
                    emit(s,block,0,valid)
                }
                emitted+=valid;progress(emitted,frames)
            }
            for(i in 0 until n){
                val index=(offset+i)%W
                count[index]=0f
                for(s in names.indices){sum[s][index]=0f;sum[s][W+index]=0f}
            }
            start+=STEP
        }
        require(emitted==frames)
    }
    fun separate(model:File,input:File,directory:File,cancelled:()->Boolean={false},progress:(Long,Long)->Unit={_,_->}):Map<String,File>{
        val frames=AlignedWav.frames(input)
        require(requireNotNull(directory.absoluteFile.parentFile).usableSpace >= (names.size+1L)*input.length()+32L*1024*1024){"Insufficient storage for MDX23C stems"}
        require(directory.mkdirs())
        val files=names.associateWith{File(directory,it+".wav")}
        val outputs=mutableListOf<DataOutputStream>()
        try {
            RandomAccessFile(input,"r").use { src ->
                val header=ByteArray(44);src.readFully(header)
                for(f in files.values){
                    val out=DataOutputStream(f.outputStream().buffered())
                    outputs.add(out);out.write(header)
                }
                withSession(model){env,session->
                    demix(frames,cancelled,read={start,length,border->
                        val mix=FloatArray(2*W)
                        val indices=LongArray(W){i->
                            val j=when {
                                i<length->i.toLong()
                                length>W/2->FiveStemSpectral.reflect(i.toLong(),length.toLong())
                                else->-1L
                            }
                            if(j<0)-1L else {
                                val p=start+j-border
                                if(border>0)FiveStemSpectral.reflect(p,frames) else p
                            }
                        }
                        var lo=Long.MAX_VALUE
                        var hi=-1L
                        for(index in indices)if(index>=0){lo=minOf(lo,index);hi=maxOf(hi,index)}
                        require(hi>=lo)
                        val raw=ByteArray(((hi-lo+1)*4).toInt())
                        src.seek(44+lo*4);src.readFully(raw)
                        val data=java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        for(i in indices.indices)if(indices[i]>=0){
                            val index=((indices[i]-lo)*2).toInt()
                            mix[i]=data.get(index)/32768f
                            mix[W+i]=data.get(index+1)/32768f
                        }
                        mix
                    },infer={mix,consume->
                        predict(env,session,FiveStemSpectral.encode(mix,cancelled),cancelled){s,f->
                            consume(s,FiveStemSpectral.decode(f,cancelled))
                        }
                    },emit={s,block,_,n->
                        for(i in 0 until n)for(c in 0..1){
                            val value=(block[c*n+i]*32768f).roundToInt().coerceIn(-32768,32767)
                            outputs[s].writeShort(java.lang.Short.reverseBytes(value.toShort()).toInt())
                        }
                    },progress=progress)
                }
            }
            outputs.forEach{it.close()};outputs.clear()
            require(files.values.all{AlignedWav.valid(it,44100,frames)})
            return files
        }catch(t:Throwable){
            outputs.forEach{runCatching{it.close()}}
            directory.deleteRecursively();throw t
        }finally{outputs.forEach{runCatching{it.close()}}}
    }
}
