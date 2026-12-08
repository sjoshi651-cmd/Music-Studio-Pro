package com.musicstudiopro

import android.content.Context
import android.os.Environment
import java.io.File

/** Upgrade migration for app-owned legacy separator binaries. Never touches audio,
 * shared Downloads, Drive files, or the active SW / specialist / DrumSep models.
 */
internal object LegacySeparatorCleanup {
    private val models=setOf("htdemucs.onnx","htdemucs_6s.onnx")
    private val sixPartial="six-48f8e84945579f8ab340e083339e9221e03785dbe733a52c388200b6d3ca779a.part"
    private val quarantine=Regex("htdemucs(?:_6s)?\\.onnx\\.corrupt-[0-9a-fA-F-]{36}")
    private val sixTemp=Regex("six-stem-[0-9]+\\.tmp")

    data class Result(val removed:Int,val bytes:Long,val failed:Int)

    @Synchronized fun clean(context:Context):Result {
        val external=context.getExternalFilesDirs(null).filterNotNull().filter {
            Environment.getExternalStorageState(it)==Environment.MEDIA_MOUNTED
        }
        return cleanRoots(context.cacheDir,listOf(context.filesDir)+external)
    }

    internal fun cleanRoots(cache:File,privateRoots:List<File>):Result {
        var removed=0
        var bytes=0L
        var failed=0
        fun sweep(dir:File,accept:(String)->Boolean) {
            if(!dir.isDirectory) return
            // Refuse a redirected directory; only direct children of known roots.
            if(dir.absoluteFile!=dir.canonicalFile) return
            for(file in dir.listFiles().orEmpty()) {
                if(!accept(file.name) || !file.isFile ||
                    file.absoluteFile!=file.canonicalFile || file.canonicalFile.parentFile!=dir.canonicalFile) continue
                val length=file.length()
                if(file.delete()) { removed++;bytes+=length } else failed++
            }
        }
        sweep(cache) { it in models || quarantine.matches(it) }
        for(root in privateRoots.distinctBy { it.canonicalPath }) {
            if(root.absoluteFile!=root.canonicalFile) continue
            sweep(File(root,"ai-models")) { it in models || quarantine.matches(it) || sixTemp.matches(it) }
            sweep(File(root,"model-downloads")) { it==sixPartial }
        }
        return Result(removed,bytes,failed)
    }
}
