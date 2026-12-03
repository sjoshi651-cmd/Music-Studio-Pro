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
class AudioAnalysisRuntimeTest {
    @Test fun decodeAndAnalyzeWav() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("analysis", ".wav", context.cacheDir)
        val rate = 22050
        val frames = rate * 12
        try {
            DataOutputStream(file.outputStream().buffered()).use { out ->
                fun intLE(v:Int) = out.writeInt(Integer.reverseBytes(v))
                fun shortLE(v:Int) = out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
                out.writeBytes("RIFF"); intLE(36+frames*2); out.writeBytes("WAVEfmt ")
                intLE(16); shortLE(1); shortLE(1); intLE(rate); intLE(rate*2)
                shortLE(2); shortLE(16); out.writeBytes("data"); intLE(frames*2)
                for (i in 0 until frames) {
                    val t=i.toDouble()/rate
                    val beat=t%0.5
                    val chord=0.23*sin(2*PI*261.6256*t)+0.12*sin(2*PI*329.6276*t)+0.15*sin(2*PI*391.9954*t)
                    val pulse=exp(-beat*25)
                    shortLE(((chord*(0.25+0.75*pulse))*32767).toInt())
                }
            }
            val analysis=MusicAnalysis()
            val decoded=AudioDecoder.decode(context,Uri.fromFile(file)) { pcm,sr,ch -> analysis.accept(pcm,sr,ch) }
            assertEquals(rate,decoded.sampleRate)
            assertEquals(1,decoded.channels)
            assertEquals(frames.toLong(),decoded.frames)
            val result=analysis.finish()
            assertNotNull(result.bpm)
            assertEquals(120.0,result.bpm!!,4.0)
            assertEquals("C major",result.key)
        } finally { file.delete() }
    }
    @Test fun multipleTempoValues() {
        val rate=22050
        for (bpm in listOf(60, 75, 90, 120, 150, 180, 195)) {
            val analysis=MusicAnalysis()
            val period=60.0/bpm
            val frames=rate*16
            for (start in 0 until frames step 4096) {
                val pcm=FloatArray(min(4096,frames-start)) { i ->
                    val t=(start+i).toDouble()/rate
                    val beat=t%period
                    val chord=0.23*sin(2*PI*261.6256*t)+0.12*sin(2*PI*329.6276*t)+0.15*sin(2*PI*391.9954*t)
                    (chord*(0.25+0.75*exp(-beat*25))).toFloat()
                }
                analysis.accept(pcm,rate,1)
            }
            val result=analysis.finish()
            assertNotNull("No tempo for $bpm BPM",result.bpm)
            assertEquals("Tempo octave regression at $bpm BPM",bpm.toDouble(),result.bpm!!,4.0)
        }
    }
    @Test fun silenceIsUncertain() {
        val a=MusicAnalysis()
        a.accept(FloatArray(22050*3),22050,1)
        val r=a.finish()
        assertNull(r.bpm)
        assertNull(r.key)
    }
}
