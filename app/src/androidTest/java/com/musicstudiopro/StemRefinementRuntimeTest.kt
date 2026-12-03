package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class StemRefinementRuntimeTest {
    private fun wav(file:File, samples:ShortArray):File {
        val b=ByteBuffer.allocate(44+samples.size*2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray());b.putInt(36+samples.size*2)
        b.put("WAVEfmt ".toByteArray());b.putInt(16);b.putShort(1);b.putShort(2)
        b.putInt(44100);b.putInt(176400);b.putShort(4);b.putShort(16)
        b.put("data".toByteArray());b.putInt(samples.size*2)
        samples.forEach { b.putShort(it) }
        file.writeBytes(b.array());return file
    }
    @Test fun reconstructAndPreserve() {
        val dir=kotlin.io.path.createTempDirectory("refinement").toFile()
        try {
            val p=wav(File(dir,"other.wav"),shortArrayOf(100,-100,200,-200))
            val a=wav(File(dir,"flute.wav"),shortArrayOf(30,-30,70,-70))
            val b=wav(File(dir,"violin.wav"),shortArrayOf(20,-20,40,-40))
            val r=File(dir,"residual.wav")
            StemRefinement.residual(p,listOf(a,b),r)
            val samples=ByteBuffer.wrap(r.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(50,samples.getShort(44).toInt())
            assertEquals(-50,samples.getShort(46).toInt())
            assertEquals(90,samples.getShort(48).toInt())
            assertEquals(-90,samples.getShort(50).toInt())
            val plan=StemRefinement.replace(mapOf("other" to p), "other",mapOf("flute" to a,"violin" to b),r)
            assertEquals(setOf("flute","violin","other_residual"),plan.active.keys)
            assertEquals(p,plan.preserved["other"])
            assertTrue(p.isFile)
        } finally { dir.deleteRecursively() }
    }
    @Test fun rejectOverflowWithoutDeletingParent() {
        val dir=kotlin.io.path.createTempDirectory("overflow").toFile()
        try {
            val p=wav(File(dir,"drums.wav"),shortArrayOf(32767,0))
            val a=wav(File(dir,"kick.wav"),shortArrayOf(-32768,0))
            val r=File(dir,"residual.wav")
            assertTrue(runCatching { StemRefinement.residual(p,listOf(a),r) }.isFailure)
            assertFalse(r.exists());assertTrue(p.isFile);assertTrue(a.isFile)
        } finally { dir.deleteRecursively() }
    }
}
