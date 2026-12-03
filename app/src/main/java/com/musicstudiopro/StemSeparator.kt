package com.musicstudiopro

import android.content.Context
import android.net.Uri
import ai.onnxruntime.*
import java.io.*
import java.nio.FloatBuffer
import kotlin.math.*

class StemSeparator(private val context: Context) {
    companion object {
        const val RATE=44100
        const val WINDOW=343980
        const val OVERLAP=85995
        val names=listOf("drums","bass","other","vocals")
    }
    data class Output(val frames:Long,val files:Map<String,File>)
    fun separate(uri:Uri, directory:File, cancelled:()->Boolean={false}, progress:(Long,Long)->Unit={_,_->}, optionalModel:File?=null, sourceNames:List<String> = names):Output {
        require(sourceNames.isNotEmpty() && sourceNames.distinct().size==sourceNames.size && sourceNames.all { it.matches(Regex("[a-z0-9_]+")) })
        check(directory.mkdirs()) { "Use a new output directory" }
        val input=File(directory,"input.pcm")
        try {
            var phase=0L
            var sourceRate=0
            var frames=0L
            DataOutputStream(input.outputStream().buffered()).use { out ->
                AudioDecoder.decode(context,uri,cancelled) { pcm,rate,channels ->
                    if(sourceRate==0) sourceRate=rate
                    require(sourceRate==rate && channels in 1..2)
                    for(i in pcm.indices step channels) {
                        phase+=RATE
                        while(phase>=rate) {
                            phase-=rate
                            out.writeFloat(pcm[i])
                            out.writeFloat(pcm[i+channels-1])
                            frames++
                        }
                    }
                }
            }
            check(frames>0)
            require(frames<= (0xffffffffL-36)/4) { "WAV size limit exceeded" }
            val model=optionalModel ?: File(context.cacheDir,"htdemucs.onnx")
            if(!model.exists()) {
                require(optionalModel==null)
                val tmp=File.createTempFile("demucs-", ".tmp",context.cacheDir)
                try {
                    context.assets.open("models/htdemucs.onnx").use { src -> tmp.outputStream().use { src.copyTo(it) } }
                    check(tmp.renameTo(model))
                } finally { tmp.delete() }
            }
            val files=sourceNames.associateWith { File(directory,it+".wav") }
            val outputs=mutableListOf<DataOutputStream>()
            try {
                for(name in sourceNames) {
                    val out=DataOutputStream(files.getValue(name).outputStream().buffered())
                    outputs.add(out)
                    header(out,frames)
                }
                val env=OrtEnvironment.getEnvironment()
                OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(2)
                    env.createSession(model.absolutePath,options).use { session ->
                        RandomAccessFile(input,"r").use { source ->
                            val stride=WINDOW-OVERLAP
                            val tail=Array(sourceNames.size){Array(2){FloatArray(OVERLAP)}}
                            var start=0L
                            while(start<frames) {
                                check(!cancelled()) { "Cancelled" }
                                val valid=min(WINDOW.toLong(),frames-start).toInt()
                                val last=start+valid==frames
                                val samples=FloatArray(2*WINDOW)
                                source.seek(start*8)
                                for(i in 0 until valid) {
                                    samples[i]=source.readFloat()
                                    samples[WINDOW+i]=source.readFloat()
                                }
                                OnnxTensor.createTensor(env,FloatBuffer.wrap(samples),longArrayOf(1,2,WINDOW.toLong())).use { tensor ->
                                    session.run(mapOf(session.inputNames.single() to tensor)).use { result ->
                                        val batch=result.get(0).value as Array<*>
                                        val stems=batch.single() as Array<*>
                                        require(stems.size==sourceNames.size)
                                        val emit=if(last) valid else stride
                                        for(s in sourceNames.indices) {
                                            val channels=stems[s] as Array<*>
                                            val left=channels[0] as FloatArray
                                            val right=channels[1] as FloatArray
                                            require(left.size==WINDOW && right.size==WINDOW)
                                            for(i in 0 until emit) {
                                                val w=if(start>0 && i<OVERLAP) (i+1f)/(OVERLAP+1f) else 1f
                                                for(c in 0..1) {
                                                    val current=if(c==0) left[i] else right[i]
                                                    require(current.isFinite())
                                                    val value=if(w<1f) tail[s][c][i]*(1-w)+current*w else current
                                                    outputs[s].writeShort(java.lang.Short.reverseBytes((value.coerceIn(-1f,1f)*32767).roundToInt().toShort()).toInt())
                                                }
                                            }
                                            if(!last) {
                                                left.copyInto(tail[s][0],0,stride,WINDOW)
                                                right.copyInto(tail[s][1],0,stride,WINDOW)
                                            }
                                        }
                                        progress(start+emit,frames)
                                    }
                                }
                                if(last) break
                                start+=stride
                            }
                        }
                    }
                }
            } finally { outputs.forEach { runCatching { it.close() } } }
            check(files.values.all { it.length()==44+frames*4 })
            input.delete()
            return Output(frames,files)
        } catch(t:Throwable) {
            directory.deleteRecursively()
            throw t
        }
    }
    private fun header(out:DataOutputStream,frames:Long) {
        fun intLE(v:Int)=out.writeInt(Integer.reverseBytes(v))
        fun shortLE(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
        out.writeBytes("RIFF"); intLE((36+frames*4).toInt()); out.writeBytes("WAVEfmt ")
        intLE(16); shortLE(1); shortLE(2); intLE(RATE); intLE(RATE*4)
        shortLE(4); shortLE(16); out.writeBytes("data"); intLE((frames*4).toInt())
    }
}
