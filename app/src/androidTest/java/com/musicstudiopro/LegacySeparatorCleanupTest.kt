package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class LegacySeparatorCleanupTest {
    @Test fun removesOnlyObsoletePrivateFiles() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"legacy-cleanup-").toFile().canonicalFile
        try {
            val cache=File(root,"cache")
            val internal=File(root,"internal")
            val sd=File(root,"sd")
            fun fixture(base:File,name:String):File=File(base,name).apply {
                parentFile!!.mkdirs()
                writeText("test")
            }
            val deleted=listOf(
                fixture(cache,"htdemucs.onnx"),
                fixture(internal,"ai-models/htdemucs_6s.onnx"),
                fixture(internal,"ai-models/htdemucs_6s.onnx.corrupt-12345678-1234-1234-1234-123456789abc"),
                fixture(sd,"ai-models/htdemucs_6s.onnx"),
                fixture(sd,"ai-models/six-stem-12345.tmp"),
                fixture(sd,"model-downloads/six-48f8e84945579f8ab340e083339e9221e03785dbe733a52c388200b6d3ca779a.part")
            )
            val kept=listOf(
                fixture(internal,"ai-models/drumsep_v2.onnx"),
                fixture(internal,"ai-models/multi-roformer/sw/sw-production.onnx"),
                fixture(internal,"ai-models/roformer/wind/model.onnx"),
                fixture(internal,"ai-models/model-copy-12345.part"),
                fixture(internal,"model-downloads/drum-active.part"),
                fixture(internal,"stems/htdemucs.wav"),
                fixture(root,"shared/htdemucs.onnx"),
                fixture(cache,"panns-cnn14-3s.onnx")
            )
            val result=LegacySeparatorCleanup.cleanRoots(cache,listOf(internal,sd))
            check(result.removed==deleted.size && result.bytes==4L*deleted.size && result.failed==0)
            check(deleted.none { it.exists() } && kept.all { it.readText()=="test" })
            check(LegacySeparatorCleanup.cleanRoots(cache,listOf(internal,sd)).removed==0)
        } finally { root.deleteRecursively() }
    }
}
