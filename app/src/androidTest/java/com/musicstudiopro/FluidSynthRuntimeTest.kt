package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

@RunWith(AndroidJUnit4::class)
class FluidSynthRuntimeTest {
    private fun midi(file: File, velocity: Int, poly: Boolean) {
        val bytes = ByteArrayOutputStream()
        val t = DataOutputStream(bytes)
        t.write(byteArrayOf(0, 0xff.toByte(), 0x51, 3, 7, 0xa1.toByte(), 0x20))
        t.write(byteArrayOf(0, 0xc0.toByte(), 0))
        t.write(byteArrayOf(0, 0x90.toByte(), 60, velocity.toByte()))
        if (poly) t.write(byteArrayOf(0, 0x90.toByte(), 67, velocity.toByte()))
        t.write(byteArrayOf(0x83.toByte(), 0x60, 0x80.toByte(), 60, 0))
        if (poly) t.write(byteArrayOf(0, 0x80.toByte(), 67, 0))
        t.write(byteArrayOf(0, 0xff.toByte(), 0x2f, 0))
        DataOutputStream(file.outputStream()).use {
            it.writeBytes("MThd"); it.writeInt(6); it.writeShort(0); it.writeShort(1); it.writeShort(480)
            it.writeBytes("MTrk"); it.writeInt(bytes.size()); bytes.writeTo(it)
        }
    }
    private fun rms(data: ByteArray): Double {
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var sum = 0.0
        var n = 0
        while (b.remaining() >= 2 && n < 22050) {
            val v = b.short.toDouble()
            sum += v * v; n++
        }
        return sqrt(sum / n)
    }
    @Test fun nativeCancellationDoesNotPublishPartialPcm() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=java.nio.file.Files.createTempDirectory(ctx.cacheDir.toPath(),"synth-cancel-").toFile()
        try {
            val sf=File(dir,"test.sf2")
            ctx.assets.open("soundfonts/GeneralUser-GS.sf2").use { input -> sf.outputStream().use { input.copyTo(it) } }
            val m=File(dir,"test.mid")
            midi(m,100,true)
            val output=File(dir,"cancelled.pcm")
            var calls=0
            try {
                FluidSynthEngine().render(sf,m,output,44100,44100L*15,0,0) { ++calls>3 }
                fail("Expected native cancellation")
            } catch (_:java.util.concurrent.CancellationException) {}
            assertTrue(calls>3)
            assertFalse(output.exists())
            assertEquals(setOf("test.sf2","test.mid"),dir.list().orEmpty().toSet())
        } finally { dir.deleteRecursively() }
    }
    @Test fun renderAndCompare() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = java.nio.file.Files.createTempDirectory(ctx.cacheDir.toPath(), "synth-test").toFile()
        try {
            val sf = File(dir, "test.sf2")
            ctx.assets.open("soundfonts/GeneralUser-GS.sf2").use { input -> sf.outputStream().use { input.copyTo(it) } }
            val engine = FluidSynthEngine()
            fun render(name: String, velocity: Int, poly: Boolean, program: Int): ByteArray {
                val m = File(dir, "$name.mid"); midi(m, velocity, poly)
                val pcm = File(dir, "$name.pcm")
                val frames = engine.render(sf, m, pcm, 44100, 44100L * 15, 0, program)
                assertTrue("duration", frames >= 20000)
                assertEquals(frames * 4, pcm.length())
                val data = pcm.readBytes()
                assertTrue("non-silent $name", rms(data) > 1.0)
                return data
            }
            val piano = render("piano", 100, false, 0)
            val violin = render("violin", 100, false, 40)
            val quiet = render("quiet", 35, false, 0)
            val chord = render("chord", 100, true, 0)
            assertFalse("preset must change audio", piano.contentEquals(violin))
            assertTrue("velocity must affect RMS", rms(piano) > rms(quiet) * 1.2)
            assertFalse("second note must change audio", piano.contentEquals(chord))
            // Check added G4 spectral energy in left channel, not just byte differences.
            fun power(data: ByteArray, hz: Double): Double {
                val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                var re = 0.0; var im = 0.0
                for (i in 0 until 16000) {
                    val v = b.short.toDouble(); b.short
                    val angle = 2 * Math.PI * hz * i / 44100
                    val w = 0.5 - 0.5 * kotlin.math.cos(2 * Math.PI * i / 15999)
                    re += v * w * kotlin.math.cos(angle); im += v * w * kotlin.math.sin(angle)
                }
                return re * re + im * im
            }
            assertTrue("G4 energy in chord", power(chord, 392.0) > power(piano, 392.0) * 4)
            assertTrue("C4 retained", power(chord, 261.63) > power(piano, 261.63) * 0.1)
        } finally { dir.deleteRecursively() }
    }
}
