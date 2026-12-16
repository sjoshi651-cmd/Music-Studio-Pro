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
    val drumInstalled:File get()=locate("mdx23c-5stem-drumsep-fp32.onnx")
    @Synchronized fun bundledDrum(cancelled:()->Boolean={false}):File {
        val filename="mdx23c-5stem-drumsep-fp32.onnx"
        val directory=destination()
        check(directory.isDirectory || directory.mkdirs())
        val model=BundledAssetCache.get(context,FiveStemDrumEngine.ASSET,File(directory,filename),cancelled)
        require(model.length()==FiveStemDrumEngine.BYTES)
        verifyDigest(model,FiveStemDrumEngine.SHA)
        return model
    }
    @Synchronized fun importDrum(uri:Uri):File = context.contentResolver.openInputStream(uri)!!.use { installDrum(it) }
    @Synchronized fun installDrum(input:InputStream):File {
        val directory=destination();check(directory.isDirectory || directory.mkdirs())
        val target=File(directory,"mdx23c-5stem-drumsep-fp32.onnx")
        require(directory.usableSpace>=FiveStemDrumEngine.BYTES)
        val tmp=File.createTempFile("drumsep-", ".tmp",directory)
        try {
            tmp.outputStream().buffered().use { out ->
                val buffer=ByteArray(65536)
                var total=0L
                while(true){val n=input.read(buffer);if(n<0)break;total+=n;require(total<=FiveStemDrumEngine.BYTES);out.write(buffer,0,n)}
                require(total==FiveStemDrumEngine.BYTES)
            }
            verifyDigest(tmp,FiveStemDrumEngine.SHA)
            FiveStemDrumEngine().withSession(tmp){_,_->Unit}
            verifiedOrQuarantine("mdx23c-5stem-drumsep-fp32.onnx",FiveStemDrumEngine.SHA)?.let { return it }
            check(tmp.renameTo(target))
            return target
        } finally {tmp.delete()}
    }
    @Synchronized fun copyDrumToSelectedStorage():File {
        val source=drumInstalled
        val sha=FiveStemDrumEngine.SHA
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
