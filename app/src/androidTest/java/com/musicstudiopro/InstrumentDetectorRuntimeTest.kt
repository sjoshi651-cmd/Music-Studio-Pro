package com.musicstudiopro

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.DataOutputStream
import kotlin.math.*

@RunWith(AndroidJUnit4::class)
class InstrumentDetectorRuntimeTest {
    @Test fun bothModelsRun() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File.createTempFile("classifier",".wav",context.cacheDir)
        val rate=32000
        val frames=rate*3
        try {
            DataOutputStream(file.outputStream().buffered()).use { out ->
                fun intLE(v:Int)=out.writeInt(Integer.reverseBytes(v))
                fun shortLE(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
                out.writeBytes("RIFF"); intLE(36+frames*2); out.writeBytes("WAVEfmt ")
                intLE(16); shortLE(1); shortLE(1); intLE(rate); intLE(rate*2)
                shortLE(2); shortLE(16); out.writeBytes("data"); intLE(frames*2)
                for(i in 0 until frames) {
                    val t=i.toDouble()/rate
                    shortLE((12000*sin(2*PI*440*t)*exp(-(t%0.5)*5)).toInt())
                }
            }
            val seen=mutableMapOf<String,Int>()
            val hits=InstrumentDetector(context).detect(Uri.fromFile(file),onModel={ name,scores ->
                assertTrue(scores.all { it.isFinite() && it in 0f..1f })
                assertTrue(scores.any { it>0f })
                seen[name]=scores.size
            })
            assertEquals(mapOf("panns-cnn14-3s.onnx" to 527,"yamnet.onnx" to 521),seen)
            assertTrue(hits.all { it.label.isNotBlank() && it.score in 0.15f..1f })
        } finally { file.delete() }
    }
}
