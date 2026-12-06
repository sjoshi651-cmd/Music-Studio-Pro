package com.musicstudiopro

import android.content.Context
import android.net.Uri
import ai.onnxruntime.*
import java.io.File

/** Private optional model storage. Expected digest must come from a trusted catalog. */
class RoformerModelStore(private val context:Context) {
    private val internalRoot=File(context.filesDir,"ai-models/roformer")
    private fun sdRoots():List<File> = context.getExternalFilesDirs(null).filterNotNull()
        .filter { android.os.Environment.isExternalStorageRemovable(it) &&
            android.os.Environment.getExternalStorageState(it)==android.os.Environment.MEDIA_MOUNTED }
        .map { File(it,"ai-models/roformer") }
    fun sdAvailable():Boolean = sdRoots().isNotEmpty()
    fun preferSd():Boolean = context.getSharedPreferences("model-storage",Context.MODE_PRIVATE).getBoolean("sd",false)
    fun setPreferSd(value:Boolean) {
        require(!value || sdAvailable()) {"No writable removable SD card"}
        context.getSharedPreferences("model-storage",Context.MODE_PRIVATE).edit().putBoolean("sd",value).apply()
    }
    private fun destinationRoot():File = if(preferSd()) sdRoots().firstOrNull()
        ?: error("Selected SD card is unavailable") else internalRoot
    private fun roots():List<File> = listOf(internalRoot)+sdRoots()
    @Synchronized fun install(modelUri:Uri,manifestUri:Uri,expectedSha:String):RoformerEngine.Model {
        require(expectedSha.matches(Regex("[0-9a-f]{64}")))
        val catalog=context.assets.open("private-model-catalog.json").bufferedReader().use { DriveRoformerDownloads.parseCatalog(it.readText()) }
        val trusted=catalog.firstOrNull { it.sha==expectedSha }
        fun verifyManifest(file:File) { trusted?.let { ModelManager.verifyDigest(file,it.manifestSha) } }
        val root=destinationRoot()
        check(root.isDirectory || root.mkdirs()) {"Cannot create model storage"}
        val tmp=kotlin.io.path.createTempDirectory(root.toPath(),"install-").toFile()
        try {
            val manifest=File(tmp,"manifest.json")
            val model=File(tmp,"model.onnx")
            fun copy(uri:Uri,file:File,limit:Long){
                context.contentResolver.openInputStream(uri)!!.use { input ->
                    file.outputStream().buffered().use { out ->
                        val b=ByteArray(65536);var total=0L
                        while(true){val n=input.read(b);if(n<0)break;total+=n;require(total<=limit);require(root.usableSpace>=n.toLong()) {"Insufficient model storage"};out.write(b,0,n)}
                    }
                }
            }
            copy(manifestUri,manifest,65536)
            verifyManifest(manifest)
            // Explicit reinstall can repair corrupt copies on either mounted volume.
            var verified: RoformerEngine.Model? = null
            for (volume in roots()) {
                for (dir in volume.listFiles().orEmpty().filter { it.isDirectory && it.name.endsWith("-"+expectedSha) }) {
                    val valid=runCatching {
                        val old=RoformerEngine.Model.read(File(dir,"model.onnx"),File(dir,"manifest.json"))
                        require(old.sha==expectedSha && !old.diagnostic && dir.name==old.target+"-"+old.sha)
                        ModelManager.verifyDigest(old.file,expectedSha)
                        verifyManifest(File(dir,"manifest.json"))
                        old
                    }.getOrNull()
                    if(valid!=null) {
                        if(verified==null)verified=valid
                    } else {
                        check(dir.renameTo(File(volume,"corrupt-"+java.util.UUID.randomUUID()))) { "Cannot quarantine corrupt model" }
                    }
                }
            }
            verified?.let { return it }
            copy(modelUri,model,800L*1024*1024)
            val m=RoformerEngine.Model.read(model,manifest)
            require(m.sha==expectedSha && !m.diagnostic)
            trusted?.let { require(m.target==it.target && model.length()==it.bytes) }
            ModelManager.verifyDigest(model,expectedSha)
            val shape=longArrayOf(1,m.spec.frames.toLong(),m.spec.width.toLong())
            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(1);opts.setInterOpNumThreads(1)
                opts.setMemoryPatternOptimization(false);opts.setCPUArenaAllocator(false)
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
                OrtEnvironment.getEnvironment().createSession(model.absolutePath,opts).use { session ->
                    require(session.inputNames==setOf("spectral") && session.outputNames==setOf("mask"))
                    for(node in listOf(session.inputInfo.getValue("spectral"),session.outputInfo.getValue("mask"))){
                        val t=node.info as TensorInfo
                        require(t.type==OnnxJavaType.FLOAT && t.shape.contentEquals(shape))
                    }
                }
            }
            val dest=File(root,m.target+"-"+expectedSha)
            if(dest.exists()) {
                val good=runCatching {
                    val old=RoformerEngine.Model.read(File(dest,"model.onnx"),File(dest,"manifest.json"))
                    require(old.sha==expectedSha && old.target==m.target && !old.diagnostic)
                    ModelManager.verifyDigest(old.file,expectedSha)
                    verifyManifest(File(dest,"manifest.json"))
                }.isSuccess
                if(!good) check(dest.renameTo(File(root,"corrupt-"+java.util.UUID.randomUUID()))) { "Cannot quarantine corrupt model" }
            }
            if(!dest.exists())check(tmp.renameTo(dest))
            val installed=RoformerEngine.Model.read(File(dest,"model.onnx"),File(dest,"manifest.json"))
            ModelManager.verifyDigest(installed.file,expectedSha)
            return installed
        }finally{tmp.deleteRecursively()}
    }
    /** Copy to the selected volume; retain the source until explicit deletion is authorized. */
    @Synchronized fun copyToSelectedStorage(sha:String):RoformerEngine.Model {
        val source=installed().firstOrNull { it.sha==sha } ?: error("Model unavailable")
        ModelManager.verifyDigest(source.file,sha)
        val root=destinationRoot()
        check(root.isDirectory || root.mkdirs())
        val dest=File(root,source.target+"-"+sha)
        if(dest.exists()){
            val existing=RoformerEngine.Model.read(File(dest,"model.onnx"),File(dest,"manifest.json"))
            require(existing.sha==sha && !existing.diagnostic)
            ModelManager.verifyDigest(existing.file,sha)
            return existing
        }
        val manifest=File(source.file.parentFile,"manifest.json")
        require(root.usableSpace>=source.file.length()+manifest.length())
        val tmp=kotlin.io.path.createTempDirectory(root.toPath(),"install-").toFile()
        try {
            source.file.copyTo(File(tmp,"model.onnx"))
            manifest.copyTo(File(tmp,"manifest.json"))
            val copied=RoformerEngine.Model.read(File(tmp,"model.onnx"),File(tmp,"manifest.json"))
            require(copied.sha==sha && !copied.diagnostic)
            ModelManager.verifyDigest(copied.file,sha)
            check(tmp.renameTo(dest))
            return RoformerEngine.Model.read(File(dest,"model.onnx"),File(dest,"manifest.json"))
        } finally { tmp.deleteRecursively() }
    }
    fun installed():List<RoformerEngine.Model> = roots().flatMap { it.listFiles().orEmpty().toList() }.filter{it.isDirectory && !it.name.startsWith("install-")}.mapNotNull { dir ->
        runCatching { RoformerEngine.Model.read(File(dir,"model.onnx"),File(dir,"manifest.json")).also { require(!it.diagnostic);require(dir.name==it.target+"-"+it.sha) } }.getOrNull()
    }.distinctBy { it.sha }
}
