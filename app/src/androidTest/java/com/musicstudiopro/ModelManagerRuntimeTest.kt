package com.musicstudiopro

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*

@RunWith(AndroidJUnit4::class)
class ModelManagerRuntimeTest {
    @Test fun rejectInvalidDigest() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File.createTempFile("invalid-model",".onnx",context.cacheDir)
        try {
            file.writeText("not a model")
            assertTrue(runCatching { ModelManager.verifyDigest(file,ModelManager.SHA) }.isFailure)
        } finally { file.delete() }
    }
    @Test fun sixStemInference() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val model=context.assets.open("models/htdemucs_6s_test.onnx").use { ModelManager(context).install(it) }
        val file=File.createTempFile("six-input",".wav",context.cacheDir)
        val dir=File(context.cacheDir,"six-"+java.util.UUID.randomUUID())
        val frames=44100
        try {
            DataOutputStream(file.outputStream().buffered()).use { out ->
                fun i(v:Int)=out.writeInt(Integer.reverseBytes(v))
                fun s(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
                out.writeBytes("RIFF"); i(36+frames*4); out.writeBytes("WAVEfmt ")
                i(16); s(1); s(2); i(44100); i(176400); s(4); s(16); out.writeBytes("data"); i(frames*4)
                repeat(frames) { n ->
                    val v=(10000*kotlin.math.sin(2*Math.PI*440*n/44100)).toInt()
                    s(v); s(v)
                }
            }
            val result=StemSeparator(context).separate(Uri.fromFile(file),dir,optionalModel=model,sourceNames=ModelManager.sources)
            assertEquals(ModelManager.sources.toSet(),result.files.keys)
            assertEquals(frames.toLong(),result.frames)
            assertTrue(result.files.values.all { it.length()==44L+frames*4L })
        } finally { file.delete(); dir.deleteRecursively() }
    }
}
