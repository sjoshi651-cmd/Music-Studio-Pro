package com.musicstudiopro

import android.content.Context
import android.net.Uri
import ai.onnxruntime.*
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

class ModelManager(private val context:Context) {
    companion object {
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
    private val internalDirectory=File(context.filesDir,"ai-models")
    private fun sdDirectories()=context.getExternalFilesDirs(null).filterNotNull()
        .filter { android.os.Environment.isExternalStorageRemovable(it) &&
            android.os.Environment.getExternalStorageState(it)==android.os.Environment.MEDIA_MOUNTED }
        .map { File(it,"ai-models") }
    private fun destination():File = if(RoformerModelStore(context).preferSd())
        sdDirectories().firstOrNull() ?: error("Selected SD card unavailable") else internalDirectory
    private fun existing(name:String):File? = (listOf(internalDirectory)+sdDirectories())
        .map { File(it,name) }.firstOrNull { it.isFile }
    private fun locate(name:String):File = existing(name) ?: File(internalDirectory,name)
    private fun verifiedOrQuarantine(name: String, sha: String): File? {
        val candidates=(listOf(internalDirectory)+sdDirectories()).map { File(it,name) }
        var valid: File? = null
        for(file in candidates.filter { it.isFile }) {
            try { verifyDigest(file,sha); if(valid==null)valid=file }
            catch(e: IllegalArgumentException) {
                val bad=File(file.parentFile,file.name+".corrupt-"+java.util.UUID.randomUUID())
                check(file.renameTo(bad)) { "Cannot quarantine corrupt model" }
            }
        }
        return valid
    }
    val drumInstalled:File get()=locate("drumsep_v2.onnx")
    @Synchronized fun importDrum(uri:Uri):File = context.contentResolver.openInputStream(uri)!!.use { installDrum(it) }
    @Synchronized fun installDrum(input:InputStream):File {
        verifiedOrQuarantine("drumsep_v2.onnx",DrumSepEngine.SHA)?.let { return it }
        val directory=destination();check(directory.isDirectory || directory.mkdirs())
        val target=File(directory,"drumsep_v2.onnx")
        require(directory.usableSpace>=168050967L)
        val tmp=File.createTempFile("drumsep-", ".tmp",directory)
        try {
            tmp.outputStream().buffered().use { out ->
                val buffer=ByteArray(65536)
                var total=0L
                while(true){val n=input.read(buffer);if(n<0)break;total+=n;require(total<=168050967L);out.write(buffer,0,n)}
                require(total==168050967L)
            }
            verifyDigest(tmp,DrumSepEngine.SHA)
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(1)
                options.setInterOpNumThreads(1)
                options.setMemoryPatternOptimization(false)
                options.setCPUArenaAllocator(false)
                android.util.Log.i("DrumSepMemory","before install validation session")
                OrtEnvironment.getEnvironment().createSession(tmp.absolutePath,options).use { session ->
                    android.util.Log.i("DrumSepMemory","install validation session ready")
                    require(session.inputNames==setOf("mix","mag") && session.outputNames==setOf("freq_out","time_out"))
                    fun checkTensor(info:NodeInfo,shape:LongArray){
                        val t=info.info as TensorInfo
                        require(t.type==OnnxJavaType.FLOAT && t.shape.contentEquals(shape))
                    }
                    checkTensor(session.inputInfo.getValue("mix"),longArrayOf(1,2,441000))
                    checkTensor(session.inputInfo.getValue("mag"),longArrayOf(1,4,2048,431))
                    checkTensor(session.outputInfo.getValue("freq_out"),longArrayOf(1,4,4,2048,431))
                    checkTensor(session.outputInfo.getValue("time_out"),longArrayOf(1,4,2,441000))
                }
            }
            check(tmp.renameTo(target))
            return target
        } finally {tmp.delete()}
    }
    @Synchronized fun copyDrumToSelectedStorage():File {
        val source=drumInstalled
        val sha=DrumSepEngine.SHA
        require(source.isFile) {"Model unavailable"}
        verifyDigest(source,sha)
        val directory=destination()
        check(directory.isDirectory || directory.mkdirs())
        val target=File(directory,source.name)
        if(target.exists()){verifyDigest(target,sha);return target}
        require(directory.usableSpace>=source.length()) {"Insufficient storage"}
        val tmp=File.createTempFile("model-copy-",".part",directory)
        try {
            source.inputStream().use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
            require(tmp.length()==source.length())
            verifyDigest(tmp,sha)
            check(!target.exists() && tmp.renameTo(target))
            return target
        } finally { tmp.delete() }
    }
}
