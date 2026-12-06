package com.musicstudiopro

import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.bollywood.BollywoodTempoSync
import com.musicstudiopro.bollywood.BollywoodLoopEngine
import com.musicstudiopro.bollywood.BollywoodLayerSession
import org.junit.Test
import org.junit.Assert.*
import java.io.File
import java.io.DataOutputStream
import java.io.DataInputStream
import java.util.concurrent.CancellationException
import kotlin.math.sin

class BollywoodTempoStreamingTest {
    private fun withFixture(block: (File, File, FloatArray) -> Unit) {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "tempo-test-"+java.util.UUID.randomUUID())
        check(root.mkdirs())
        try {
            val raw = File(root,"source.pcm")
            val samples = FloatArray(4410*2)
            DataOutputStream(raw.outputStream().buffered()).use { out ->
                for (i in 0 until 4410) {
                    val v = (sin(2*Math.PI*440*i/44100)*12000).toInt().toShort()
                    val right = (-v.toInt()).toShort()
                    samples[i*2] = v.toFloat()/32768f
                    samples[i*2+1] = right.toFloat()/32768f
                    out.writeShort(java.lang.Short.reverseBytes(v).toInt())
                    out.writeShort(java.lang.Short.reverseBytes(right).toInt())
                }
            }
            block(root,raw,samples)
        } finally { root.deleteRecursively() }
    }

    @Test fun streamingMatchesReferenceAtFasterAndSlowerBpm() = withFixture { root, raw, samples ->
        for (bpm in listOf(60.0,180.0,240.0)) {
            val dest = File(root,"tempo-$bpm.f32")
            val reference = BollywoodTempoSync.stretch(samples,120.0,bpm)
            val frames = BollywoodTempoSync.stretchFile(raw,dest,samples.size/2,120.0,bpm)
            assertEquals(reference.size/2,frames)
            assertEquals(frames*8L,dest.length())
            DataInputStream(dest.inputStream().buffered()).use { input ->
                for (expected in reference) assertEquals(expected,input.readFloat(),0.000001f)
            }
        }
    }

    @Test fun diskLoopMatchesMemoryAcrossRepeatBoundary() = withFixture { root, raw, samples ->
        val dest = File(root,"tempo.f32")
        val frames = BollywoodTempoSync.stretchFile(raw,dest,samples.size/2,120.0,60.0)
        val layer = BollywoodLayerSession.Layer(bank=0,program=0,startMs=0,endMs=1000,
            repeat=true,sourceBpm=120.0,targetBpm=60.0)
        BollywoodLoopEngine.prepare(samples,layer,44100,120.0).use { memory ->
            BollywoodLoopEngine.prepareDisk(dest,frames,layer,44100).use { disk ->
                val a = FloatArray(4096*2)
                val b = FloatArray(4096*2)
                for (position in listOf(0L,frames.toLong()-100,frames.toLong(),43000L)) {
                    memory.read(position,a)
                    disk.read(position,b)
                    assertArrayEquals(a,b,0.000001f)
                }
            }
        }
    }

    @Test fun cancellationRemovesPartialTempoFile() = withFixture { root,raw,samples ->
        val dest = File(root,"tempo.f32")
        var checks = 0
        try {
            BollywoodTempoSync.stretchFile(raw,dest,samples.size/2,120.0,60.0) { ++checks > 2 }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertFalse(dest.exists())
            assertTrue(raw.isFile)
        }
    }

    @Test fun rejectsTempoOutsideSupportedRange() {
        try {
            BollywoodTempoSync.targetFrames(44100,120.0,0.0)
            fail("Expected validation failure")
        } catch (_: IllegalArgumentException) { }
        try {
            BollywoodTempoSync.targetFrames(44100*120,120.0,60.0)
            fail("Expected duration validation failure")
        } catch (_: IllegalArgumentException) { }
    }
}
