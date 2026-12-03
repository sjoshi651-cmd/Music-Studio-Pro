package com.musicstudiopro

import android.content.Context
import android.net.Uri
import ai.onnxruntime.*
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

class ModelManager(private val context:Context) {
    companion object {
        const val URL="https://huggingface.co/StemSplitio/htdemucs-6s-onnx/resolve/52c122c298c21fb0c74e7f04fe6e5d9c1f6dceef/htdemucs_6s.onnx"
        const val SHA="48f8e84945579f8ab340e083339e9221e03785dbe733a52c388200b6d3ca779a"
        val sources=listOf("drums","bass","other","vocals","guitar","piano")
        fun verifyDigest(file:File, expected:String) {
            val digest=MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer=ByteArray(65536)
                while(true) { val n=input.read(buffer); if(n<0) break; digest.update(buffer,0,n) }
            }
            require(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }==expected) { "Model checksum mismatch" }
        }
    }
    private val directory=File(context.filesDir,"ai-models")
    val installed:File get()=File(directory,"htdemucs_6s.onnx")
    fun importModel(uri:Uri):File {
        return context.contentResolver.openInputStream(uri)!!.use { install(it) }
    }
    @Synchronized fun install(input:InputStream):File {
        directory.mkdirs()
        if(installed.isFile) { verifyDigest(installed,SHA); return installed }
        val tmp=File.createTempFile("six-stem-", ".tmp",directory)
        try {
            tmp.outputStream().buffered().use { out ->
                val buffer=ByteArray(65536)
                var total=0L
                while(true) {
                    val n=input.read(buffer); if(n<0) break
                    total+=n
                    require(total<=300_000_000L) { "Unexpected model size" }
                    out.write(buffer,0,n)
                }
            }
            verifyDigest(tmp,SHA)
            val env=OrtEnvironment.getEnvironment()
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(2)
                env.createSession(tmp.absolutePath,options).use { session ->
                    require(session.inputNames==setOf("mix") && session.outputNames==setOf("stems"))
                    val i=session.inputInfo.getValue("mix").info as TensorInfo
                    val o=session.outputInfo.getValue("stems").info as TensorInfo
                    require(i.type==OnnxJavaType.FLOAT && o.type==OnnxJavaType.FLOAT)
                    require(i.shape.contentEquals(longArrayOf(1,2,343980)))
                    require(o.shape.contentEquals(longArrayOf(1,6,2,343980)))
                }
            }
            check(tmp.renameTo(installed))
            return installed
        } finally { tmp.delete() }
    }
}
