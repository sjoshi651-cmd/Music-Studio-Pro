package com.musicstudiopro

import com.musicstudiopro.bollywood.BollywoodAudioRenderer
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.Assert.*
import java.io.File
import java.io.RandomAccessFile
import java.io.DataOutputStream
import java.util.concurrent.CancellationException

class BollywoodMemoryRegressionTest {
    @Test fun heapBudgetRejectsOversizedCycles() {
        val mib = 1024L * 1024
        assertTrue(BollywoodAudioRenderer.fitsHeap(44100, 0, 32*mib))
        assertFalse(BollywoodAudioRenderer.fitsHeap(44100*120, 44100*120, 64*mib))
        assertFalse(BollywoodAudioRenderer.fitsHeap(44100, 0, 8*mib))
        assertTrue(BollywoodAudioRenderer.fitsHeap(44100*120, 44100*120, 256*mib))
    }

    private fun wav(file: File, frames: Int) {
        DataOutputStream(file.outputStream().buffered()).use { out ->
            fun int(v: Int) = out.writeInt(Integer.reverseBytes(v))
            fun short(v: Int) = out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
            out.writeBytes("RIFF"); int(36+frames*4); out.writeBytes("WAVEfmt ")
            int(16); short(1); short(2); int(44100); int(176400); short(4); short(16)
            out.writeBytes("data"); int(frames*4)
            val block = ByteArray(4096*4)
            block[0] = 42
            var left = frames
            while (left > 0) {
                val n = minOf(left,4096)
                out.write(block,0,n*4)
                left -= n
            }
        }
    }

    @Test fun longMixPreservesFinalPartialBlock() {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "memory-test-"+java.util.UUID.randomUUID())
        check(dir.mkdirs())
        try {
            val input = File(dir,"input.wav")
            val output = File(dir,"output.wav")
            wav(input,44100*120+13)
            BollywoodAudioRenderer().render(input,File(dir,"unused.sf2"),emptyList(),output)
            assertEquals(input.length(),output.length())
            RandomAccessFile(input,"r").use { a ->
                RandomAccessFile(output,"r").use { b ->
                    val x = ByteArray(16384)
                    val y = ByteArray(16384)
                    var remaining = a.length()
                    while (remaining > 0) {
                        val n = minOf(remaining,x.size.toLong()).toInt()
                        a.readFully(x,0,n); b.readFully(y,0,n)
                        assertArrayEquals(x,y)
                        remaining -= n
                    }
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun cancelledMixLeavesNoOutputOrWorkDirectory() {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "memory-test-"+java.util.UUID.randomUUID())
        check(dir.mkdirs())
        try {
            val input = File(dir,"input.wav")
            val output = File(dir,"output.wav")
            wav(input,44100)
            var calls = 0
            try {
                BollywoodAudioRenderer().render(input,File(dir,"unused.sf2"),emptyList(),output) { ++calls > 2 }
                fail("Expected cancellation")
            } catch (_: CancellationException) {
                assertFalse(output.exists())
                assertEquals(listOf("input.wav"),dir.list()?.sorted())
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun rawDiskLoopMatchesMemoryWithZeroPadding() {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "raw-loop-test-"+java.util.UUID.randomUUID())
        check(dir.mkdirs())
        try {
            val raw = File(dir,"note.pcm")
            val frames = 44100
            val samples = FloatArray(frames*2)
            DataOutputStream(raw.outputStream().buffered()).use { out ->
                for (i in 0 until 20000) {
                    val left = ((i%200)-100).toShort()
                    val right = (-left.toInt()).toShort()
                    samples[i*2] = left.toFloat()/32768f
                    samples[i*2+1] = right.toFloat()/32768f
                    out.writeShort(java.lang.Short.reverseBytes(left).toInt())
                    out.writeShort(java.lang.Short.reverseBytes(right).toInt())
                }
            }
            val layer = com.musicstudiopro.bollywood.BollywoodLayerSession.Layer(
                bank=0,program=0,startMs=0,endMs=3000,repeat=true)
            com.musicstudiopro.bollywood.BollywoodLoopEngine.prepare(samples,layer,132300).use { memory ->
                com.musicstudiopro.bollywood.BollywoodLoopEngine.prepareDisk(raw,frames,layer,132300,rawPcm16=true).use { disk ->
                    val a = FloatArray(4096*2)
                    val b = FloatArray(4096*2)
                    for (position in listOf(0L,19000L,30000L,44000L,44100L,132000L)) {
                        memory.read(position,a)
                        disk.read(position,b)
                        assertArrayEquals(a,b,0.000001f)
                    }
                }
            }
        } finally { dir.deleteRecursively() }
    }
}
