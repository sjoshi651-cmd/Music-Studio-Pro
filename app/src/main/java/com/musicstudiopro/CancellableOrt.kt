package com.musicstudiopro

import ai.onnxruntime.OnnxTensorLike
import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtSession
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The watcher owns no tensor or session; join it before closing native RunOptions. */
internal object CancellableOrt {
    fun run(session:OrtSession, inputs:Map<String,OnnxTensorLike>, outputs:Set<String>,
            cancelled:()->Boolean):OrtSession.Result = run(session,inputs,outputs,cancelled,emptyMap())
    fun run(session:OrtSession, inputs:Map<String,OnnxTensorLike>, outputs:Set<String>,
            cancelled:()->Boolean,pinned:Map<String,OnnxValue>):OrtSession.Result {
        if(cancelled()) throw CancellationException()
        OrtSession.RunOptions().use { options ->
            val finished=CountDownLatch(1)
            val watcher=Thread({
                try {
                    while(!finished.await(200,TimeUnit.MILLISECONDS)) {
                        if(cancelled()) {
                            options.setTerminate(true)
                            break
                        }
                    }
                } catch(e:Exception) {
                    android.util.Log.w("CancellableOrt","Native cancellation watcher stopped",e)
                }
            },"onnx-cancel")
            watcher.isDaemon=true
            watcher.start()
            try {
                val result=if(pinned.isEmpty()) session.run(inputs,outputs,options) else session.run(inputs,emptySet<String>(),pinned,options)
                if(cancelled()) { result.close();throw CancellationException() }
                return result
            } catch(e:Exception) {
                if(cancelled()) throw CancellationException("Separation cancelled")
                throw e
            } finally {
                finished.countDown()
                var interrupted=false
                while(watcher.isAlive) {
                    try { watcher.join() } catch(e:InterruptedException) { interrupted=true }
                }
                if(interrupted) Thread.currentThread().interrupt()
            }
        }
    }
}
