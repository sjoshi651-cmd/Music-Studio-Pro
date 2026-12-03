package com.musicstudiopro

import android.content.Context
import android.net.Uri
import ai.onnxruntime.*
import java.io.File

/** Private optional model storage. Expected digest must come from a trusted catalog. */
class RoformerModelStore(private val context:Context) {
    private val root=File(context.filesDir,"ai-models/roformer")
    @Synchronized fun install(modelUri:Uri,manifestUri:Uri,expectedSha:String):RoformerEngine.Model {
        require(expectedSha.matches(Regex("[0-9a-f]{64}")))
        root.mkdirs()
        val tmp=kotlin.io.path.createTempDirectory(root.toPath(),"install-").toFile()
        try {
            val manifest=File(tmp,"manifest.json")
            val model=File(tmp,"model.onnx")
            fun copy(uri:Uri,file:File,limit:Long){
                context.contentResolver.openInputStream(uri)!!.use { input ->
                    file.outputStream().buffered().use { out ->
                        val b=ByteArray(65536);var total=0L
                        while(true){val n=input.read(b);if(n<0)break;total+=n;require(total<=limit);out.write(b,0,n)}
                    }
                }
            }
            copy(manifestUri,manifest,65536)
            copy(modelUri,model,800L*1024*1024)
            val m=RoformerEngine.Model.read(model,manifest)
            require(m.sha==expectedSha && !m.diagnostic)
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
            if(!dest.exists())check(tmp.renameTo(dest))
            val installed=RoformerEngine.Model.read(File(dest,"model.onnx"),File(dest,"manifest.json"))
            ModelManager.verifyDigest(installed.file,expectedSha)
            return installed
        }finally{tmp.deleteRecursively()}
    }
    fun installed():List<RoformerEngine.Model> = root.listFiles().orEmpty().filter{it.isDirectory && !it.name.startsWith("install-")}.mapNotNull { dir ->
        runCatching { RoformerEngine.Model.read(File(dir,"model.onnx"),File(dir,"manifest.json")).also { require(!it.diagnostic);require(dir.name==it.target+"-"+it.sha) } }.getOrNull()
    }
}
