package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.io.DataOutputStream
import android.net.Uri
import kotlin.math.*

@RunWith(AndroidJUnit4::class)
class BasicPitchRuntimeTest {
    @Test fun overlappingNotesAndMidiMetadata() {
        val decoder = BasicPitchEngine.NoteDecoder()
        for (frame in 0L..30L) {
            val n = FloatArray(88)
            val o = FloatArray(88)
            val c = FloatArray(264)
            if(frame in 2L..20L) { n[39]=0.8f; c[117]=0.9f }
            if(frame in 8L..25L) { n[46]=0.7f; c[138]=0.9f }
            if(frame==2L) o[39]=0.9f
            if(frame==8L) o[46]=0.9f
            decoder.accept(frame,n,o,c)
        }
        val notes=decoder.finish(1.0)
        assertEquals(listOf(60,67),notes.map{it.pitch})
        assertTrue(notes[0].end>notes[1].start)
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val output=File(context.cacheDir,"test-"+java.util.UUID.randomUUID()+".mid")
        try {
            MidiWriter.write(notes,output,90.0,"C major")
            val bytes=output.readBytes()
            assertEquals("MThd",String(bytes,0,4,Charsets.US_ASCII))
            assertTrue(bytes.asList().windowed(5).any{it==listOf(0xff.toByte(),0x59.toByte(),2.toByte(),0.toByte(),0.toByte())})
        } finally { output.delete() }
    }
    @Test fun enharmonicKeyMetadataIsNotDropped() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File(context.cacheDir,"key-"+java.util.UUID.randomUUID()+".mid")
        try {
            MidiWriter.write(emptyList(),file,120.0,"D# major")
            val bytes=file.readBytes()
            assertTrue(bytes.asList().windowed(5).any {
                it==listOf(0xff.toByte(),0x59.toByte(),2.toByte(),(-3).toByte(),0.toByte())
            })
        } finally { file.delete() }
    }
    @Test fun actualModelInference() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val wav=File(context.cacheDir,"pitch-"+java.util.UUID.randomUUID()+".wav")
        val rate=22050
        val frames=rate*3
        try {
            DataOutputStream(wav.outputStream().buffered()).use { out ->
                fun le32(v:Int)=out.writeInt(Integer.reverseBytes(v))
                fun le16(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
                out.writeBytes("RIFF");le32(36+frames*2);out.writeBytes("WAVEfmt ");le32(16)
                le16(1);le16(1);le32(rate);le32(rate*2);le16(2);le16(16)
                out.writeBytes("data");le32(frames*2)
                repeat(frames){i ->
                    val t=i.toDouble()/rate
                    val v=if(t in 0.2..2.6) (sin(2*PI*440*t)+0.3*sin(2*PI*880*t))*10000 else 0.0
                    le16(v.toInt())
                }
            }
            val notes=BasicPitchEngine(context).transcribe(Uri.fromFile(wav))
            assertTrue("Expected A4 in transcription",notes.any{it.pitch==69 && it.end-it.start>0.2})
            assertTrue(notes.all{it.start>=0 && it.end<=3.001 && it.end>it.start})
        } finally { wav.delete() }
    }
    @Test fun checkpointResumeAndCorruptionRecovery() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(context.cacheDir,"pitch-resume-"+java.util.UUID.randomUUID())
        check(dir.mkdirs())
        val wav=File(dir,"tone.wav")
        val checkpoint=File(dir,"tone.pitch-checkpoint")
        val rate=22050
        val frames=rate*6
        try {
            DataOutputStream(wav.outputStream().buffered()).use { out ->
                fun le32(v:Int)=out.writeInt(Integer.reverseBytes(v))
                fun le16(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
                out.writeBytes("RIFF");le32(36+frames*2);out.writeBytes("WAVEfmt ");le32(16)
                le16(1);le16(1);le32(rate);le32(rate*2);le16(2);le16(16)
                out.writeBytes("data");le32(frames*2)
                repeat(frames){i->le16((10000*sin(2*PI*440*i/rate)).toInt())}
            }
            val engine=BasicPitchEngine(context)
            val baseline=engine.transcribe(Uri.fromFile(wav))
            assertTrue(baseline.isNotEmpty())
            var pause=false
            try {
                engine.transcribe(Uri.fromFile(wav),{pause},checkpoint){pause=true}
                fail("Expected cancellation")
            } catch (_:java.util.concurrent.CancellationException) {}
            assertTrue(checkpoint.length()>36)
            assertEquals(baseline,engine.transcribe(Uri.fromFile(wav),checkpoint=checkpoint))
            java.io.RandomAccessFile(checkpoint,"rw").use { f ->
                f.seek(40)
                val old=f.readUnsignedByte()
                f.seek(40)
                f.writeByte(old xor 1)
            }
            assertEquals(baseline,engine.transcribe(Uri.fromFile(wav),checkpoint=checkpoint))
        } finally { dir.deleteRecursively() }
    }
    @Test fun resamplingPreservesDurationAndTone() {
        for(rate in listOf(8000,16000,22050,44100,48000,96000)) {
            val samples=ArrayList<Float>()
            val resampler=BasicPitchEngine.Resampler(rate){samples.add(it)}
            repeat(rate){i->resampler.accept((0.5*sin(2*PI*440*i/rate)).toFloat())}
            resampler.finish()
            assertEquals(22050,samples.size)
            var error=0.0
            var signal=0.0
            for(i in 100 until samples.size-100){
                val expected=0.5*sin(2*PI*440*i/22050)
                error+=(samples[i]-expected).pow(2)
                signal+=expected.pow(2)
            }
            assertTrue("Tone distortion at $rate Hz",error/signal<0.001)
        }
    }
    @Test fun resamplingRejectsAliasing() {
        var power=0.0
        var count=0
        val resampler=BasicPitchEngine.Resampler(48000){v->
            if(count in 100..21949) power+=v*v
            count++
        }
        repeat(48000){i->resampler.accept(sin(2*PI*18000*i/48000).toFloat())}
        resampler.finish()
        assertEquals(22050,count)
        assertTrue(power/21850<0.001)
    }
}
