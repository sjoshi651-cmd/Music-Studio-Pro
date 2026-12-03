package com.musicstudiopro

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*
import kotlin.math.*

@RunWith(AndroidJUnit4::class)
class StemSeparatorRuntimeTest {
    @Test fun multiWindowSeparation() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File.createTempFile("demucs-input",".wav",context.cacheDir)
        val dir=File(context.cacheDir,"demucs-test-"+java.util.UUID.randomUUID())
        val rate=44100
        val frames=StemSeparator.WINDOW+4096
        try {
            DataOutputStream(file.outputStream().buffered()).use { out ->
                fun intLE(v:Int)=out.writeInt(Integer.reverseBytes(v))
                fun shortLE(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
                out.writeBytes("RIFF"); intLE(36+frames*4); out.writeBytes("WAVEfmt ")
                intLE(16); shortLE(1); shortLE(2); intLE(rate); intLE(rate*4)
                shortLE(4); shortLE(16); out.writeBytes("data"); intLE(frames*4)
                for(i in 0 until frames) {
                    val t=i.toDouble()/rate
                    shortLE((9000*sin(2*PI*110*t)+4000*sin(2*PI*440*t)).toInt())
                    shortLE((9000*sin(2*PI*110*t)+4000*sin(2*PI*330*t)).toInt())
                }
            }
            val progress=mutableListOf<Long>()
            val result=StemSeparator(context).separate(Uri.fromFile(file),dir,progress={done,total ->
                assertEquals(frames.toLong(),total)
                progress.add(done)
            })
            assertEquals(frames.toLong(),result.frames)
            assertEquals(StemSeparator.names.toSet(),result.files.keys)
            assertEquals(2,progress.size)
            assertEquals(frames.toLong(),progress.last())
            assertTrue(progress.zipWithNext().all { it.first<it.second })
            var nonzero=false
            for(stem in result.files.values) {
                assertEquals(44L+frames*4L,stem.length())
                RandomAccessFile(stem,"r").use { input ->
                    assertEquals("RIFF",String(ByteArray(4).also { input.readFully(it) },Charsets.US_ASCII))
                    input.seek(24)
                    assertEquals(rate,Integer.reverseBytes(input.readInt()))
                    input.seek(40)
                    assertEquals(frames*4,Integer.reverseBytes(input.readInt()))
                    while(input.filePointer<input.length()) {
                        if(input.readShort().toInt()!=0) nonzero=true
                    }
                }
            }
            assertTrue("All stems silent",nonzero)
        } finally { file.delete(); dir.deleteRecursively() }
    }
}
