package com.musicstudiopro

import ai.onnxruntime.*
import java.io.*
import java.nio.FloatBuffer
import kotlin.math.*

/** Experimental: spectral parity and stem ordering must pass validation before UI activation. */
class DrumSepEngine {
    companion object {
        const val SHA="b05779ea756870f3fe359c63ac501dd12caf3b24d66237b1404bb4dd5b32839a"
        const val URL="https://huggingface.co/b33zy/drumsep-v2-onnx/resolve/592d7cc503b4adb75b6a9ef5514fe6bbe40367d3/drumsep_v2_w10_f16w.onnx"
        val names=listOf("kick","snare","cymbals","toms")
        const val W=441000
        const val O=110250
    }
    private fun memory(stage:String) {
        val info=android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(info)
        android.util.Log.i("DrumSepMemory","$stage pssKiB=${info.totalPss} nativeBytes=${android.os.Debug.getNativeHeapAllocatedSize()} javaUsed=${Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory()}")
    }
    fun separate(model:File, input:File, directory:File, cancelled:()->Boolean={false}, progress:(Long,Long)->Unit={_,_->}):Map<String,File> {
        ModelManager.verifyDigest(model,SHA)
        val expectedFrames = com.musicstudiopro.replacement.AlignedWav.frames(input)
        require(requireNotNull(directory.absoluteFile.parentFile).usableSpace >= names.size.toLong()*input.length()+16L*1024*1024) { "Insufficient storage for drum stems" }
        require(directory.mkdirs())
        try {
            RandomAccessFile(input,"r").use { src ->
                fun tag()=ByteArray(4).also { src.readFully(it) }.toString(Charsets.US_ASCII)
                fun intLE()=Integer.reverseBytes(src.readInt())
                fun shortLE()=java.lang.Short.reverseBytes(src.readShort()).toInt()
                require(tag()=="RIFF"); intLE(); require(tag()=="WAVE")
                require(tag()=="fmt " && intLE()==16 && shortLE()==1 && shortLE()==2 && intLE()==44100)
                require(intLE()==176400 && shortLE()==4 && shortLE()==16 && tag()=="data")
                val bytes=intLE().toLong() and 0xffffffffL
                require(bytes>0 && bytes%4==0L && src.length()==44+bytes)
                val frames=bytes/4
                val files=names.associateWith { File(directory,it+".wav") }
                val outputs=mutableListOf<DataOutputStream>()
                try {
                    val header=ByteArray(44);src.seek(0);src.readFully(header)
                    for(name in names) {
                        val out=DataOutputStream(files.getValue(name).outputStream().buffered())
                        outputs.add(out);out.write(header)
                    }
                    val env=OrtEnvironment.getEnvironment()
                    OrtSession.SessionOptions().use { options ->
                        options.setIntraOpNumThreads(1)
                        options.setInterOpNumThreads(1)
                        options.setMemoryPatternOptimization(false)
                        options.setCPUArenaAllocator(false)
                        memory("before session")
                        env.createSession(model.absolutePath,options).use { session ->
                            memory("session ready")
                            require(session.inputNames==setOf("mix","mag") && session.outputNames==setOf("freq_out","time_out"))
                            val tail=Array(4){FloatArray(2*O)}
                            var start=0L
                            while(start<frames){
                                check(!cancelled()){"Cancelled"}
                                val valid=min(W.toLong(),frames-start).toInt()
                                val last=start+valid==frames
                                val emit=if(last)valid else W-O
                                val mix=FloatArray(2*W)
                                src.seek(44+start*4)
                                for(i in 0 until valid)for(c in 0..1)mix[c*W+i]=shortLE()/32768f
                                val mag=DrumSepSpectral.encode(mix)
                                memory("spectral ready start=$start")
                                OnnxTensor.createTensor(env,FloatBuffer.wrap(mix),longArrayOf(1,2,W.toLong())).use { a ->
                                    OnnxTensor.createTensor(env,FloatBuffer.wrap(mag),longArrayOf(1,4,2048,431)).use { b ->
                                        memory("before inference")
                                        CancellableOrt.run(session,mapOf("mix" to a,"mag" to b),session.outputNames,cancelled).use { result ->
                                            memory("after inference")
                                            val freq=(result.get("freq_out").get() as OnnxTensor).floatBuffer
                                            val time=(result.get("time_out").get() as OnnxTensor).floatBuffer
                                            val size=4*2048*431
                                            require(freq.remaining()==4*size && time.remaining()==8*W)
                                            for(s in 0..3){
                                                check(!cancelled()){"Cancelled"}
                                                val f=FloatArray(size);freq.get(f)
                                                val wave=DrumSepSpectral.decode(f)
                                                for(i in wave.indices){wave[i]+=time.get();require(wave[i].isFinite())}
                                                for(i in 0 until emit)for(c in 0..1){
                                                    val w=if(start>0 && i<O)(i+1f)/(O+1f) else 1f
                                                    val v=if(w<1f)tail[s][c*O+i]*(1-w)+wave[c*W+i]*w else wave[c*W+i]
                                                    outputs[s].writeShort(java.lang.Short.reverseBytes((v.coerceIn(-1f,1f)*32767).roundToInt().toShort()).toInt())
                                                }
                                                if(!last)for(c in 0..1)wave.copyInto(tail[s],c*O,c*W+W-O,c*W+W)
                                            }
                                        }
                                    }
                                }
                                memory("chunk released")
                                progress(start+emit,frames)
                                if(last)break
                                start+=W-O
                            }
                        }
                    }
                } finally { outputs.forEach { runCatching { it.close() } } }
                check(files.values.all { com.musicstudiopro.replacement.AlignedWav.valid(it,44100,expectedFrames) })
                return files
            }
        } catch(t:Throwable){directory.deleteRecursively();throw t}
    }
}
